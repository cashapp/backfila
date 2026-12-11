package app.cash.backfila.dashboard

import app.cash.backfila.service.persistence.BackfilaDb
import app.cash.backfila.service.persistence.BackfillState
import app.cash.backfila.service.persistence.DbEventLog
import app.cash.backfila.service.persistence.DbRunPartition
import app.cash.backfila.service.persistence.RunPartitionQuery
import app.cash.backfila.ui.components.AlertError
import app.cash.backfila.ui.components.DashboardPageLayout
import app.cash.backfila.ui.pages.BackfillShowAction
import jakarta.inject.Inject
import jakarta.inject.Singleton
import kotlinx.html.div
import misk.MiskCaller
import misk.exceptions.BadRequestException
import misk.hibernate.Id
import misk.hibernate.Query
import misk.hibernate.Transacter
import misk.hibernate.newQuery
import misk.scope.ActionScoped
import misk.security.authz.Authenticated
import misk.web.Get
import misk.web.PathParam
import misk.web.QueryParam
import misk.web.Response
import misk.web.ResponseBody
import misk.web.ResponseContentType
import misk.web.actions.WebAction
import misk.web.mediatype.MediaTypes
import misk.web.toResponseBody
import okhttp3.Headers
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8

@Singleton
class EditPartitionCursorHandlerAction @Inject constructor(
  private val getBackfillStatusAction: GetBackfillStatusAction,
  @BackfilaDb private val transacter: Transacter,
  private val queryFactory: Query.Factory,
  private val dashboardPageLayout: DashboardPageLayout,
  private val caller: @JvmSuppressWildcards ActionScoped<MiskCaller?>,
) : WebAction {

  // Keep the published cursor-only entry point for callers compiled against older service versions.
  fun get(
    id: Long,
    partitionId: Long,
    cursor_snapshot: String? = null,
    new_cursor: String? = null,
  ): Response<ResponseBody> = get(id, partitionId, cursor_snapshot, new_cursor, null, null)

  @Get(PATH)
  @ResponseContentType(MediaTypes.TEXT_HTML)
  @Authenticated(capabilities = ["users"])
  fun get(
    @PathParam id: Long,
    @PathParam partitionId: Long,
    @QueryParam cursor_snapshot: String? = null,
    @QueryParam new_cursor: String? = null,
    @QueryParam new_range_end: String? = null,
    @QueryParam range_end_snapshot: String? = null,
  ): Response<ResponseBody> {
    val edit = PartitionEdit(
      cursorSnapshot = cursor_snapshot?.takeIf { it.isNotBlank() },
      newCursor = new_cursor?.takeIf { it.isNotBlank() },
      newRangeEnd = new_range_end?.takeIf { it.isNotBlank() },
      rangeEndSnapshot = range_end_snapshot,
    )
    if (edit.newCursor == null && edit.newRangeEnd == null) {
      return buildErrorResponse("A new cursor or a new range end is required.")
    }
    if (listOfNotNull(edit.newCursor, edit.newRangeEnd).any { it != it.trim() }) {
      return buildErrorResponse("The new cursor and range end must not start or end with whitespace.")
    }

    val backfill = getBackfillStatusAction.status(id)
    if (backfill.state != BackfillState.PAUSED) {
      return buildErrorResponse("Backfill must be paused. Current State: ${backfill.state}")
    }

    val partition = backfill.partitions.find { it.id == partitionId }
      ?: return buildErrorResponse("Partition $partitionId not found in backfill $id")

    return when (compareAndSetCursor(id, partitionId, edit)) {
      CursorUpdate.UPDATED -> redirectToBackfillPage(id)
      CursorUpdate.CURSOR_NOT_UTF8 -> buildErrorResponse(
        "Partition ${partition.name} has a cursor that is not valid UTF-8, so it cannot be edited here.",
      )
      CursorUpdate.SNAPSHOT_STALE -> buildErrorResponse(
        "The cursor or range end has changed since the edit form was loaded. " +
          "Current cursor: ${partition.pkey_cursor ?: "none"}, current range end: ${partition.pkey_end ?: "none"}. Reload the form and try again.",
      )
      CursorUpdate.NOT_PAUSED -> buildErrorResponse("The partition must still be paused. Reload the form and try again.")
      CursorUpdate.LEASE_ACTIVE -> buildErrorResponse(
        "Wait for the runner to release this partition before editing. If its runner crashed, resume the backfill to recover the lease, then pause it again.",
      )
      CursorUpdate.RANGE_END_NOT_EDITABLE -> buildErrorResponse(
        "Only partitions with an existing UTF-8 range end can have their end edited here, " +
          "and not for backfills measured in segments (DynamoDB) or bytes (S3).",
      )
    }
  }

  private fun buildErrorResponse(message: String): Response<ResponseBody> {
    val errorHtmlResponseBody = dashboardPageLayout.newBuilder()
      .buildHtmlResponseBody {
        div("py-20") {
          AlertError(message = "Edit partition failed. $message", label = "Try Again", onClick = "history.back(); return false;")
        }
      }
    return Response(
      body = errorHtmlResponseBody,
      statusCode = 200,
      headers = Headers.headersOf("Content-Type", MediaTypes.TEXT_HTML),
    )
  }

  private fun compareAndSetCursor(id: Long, partitionId: Long, edit: PartitionEdit): CursorUpdate =
    transacter.transaction { session ->
      val partitionRecord = queryFactory.newQuery<RunPartitionQuery>()
        .backfillRunId(Id(id))
        .partitionId(Id(partitionId))
        .uniqueResult(session)
        ?: throw BadRequestException("Partition $partitionId not found in backfill $id")

      rejection(partitionRecord, edit)?.let { return@transaction it }

      val changes = applyEdit(partitionRecord, edit)
      if (changes.isNotEmpty()) {
        session.save(
          DbEventLog(
            partitionRecord.backfill_run.id,
            partition_id = partitionRecord.id,
            user = caller.get()?.principal,
            type = DbEventLog.Type.CONFIG_CHANGE,
            message = "edited partition ${partitionRecord.partition_name}: " + changes.joinToString(", "),
          ),
        )
      }
      CursorUpdate.UPDATED
    }

  private fun rejection(partition: DbRunPartition, edit: PartitionEdit): CursorUpdate? {
    if (partition.run_state != BackfillState.PAUSED || partition.backfill_run.state != BackfillState.PAUSED) {
      return CursorUpdate.NOT_PAUSED
    }
    // Expiry alone does not stop a stalled runner from persisting its old cursor and counts.
    if (partition.lease_token != null) {
      return CursorUpdate.LEASE_ACTIVE
    }
    if (edit.newCursor != null) {
      cursorRejection(partition.pkey_cursor, edit.cursorSnapshot)?.let { return it }
    }
    if (edit.newRangeEnd != null) {
      return rangeEndRejection(partition, edit.rangeEndSnapshot)
    }
    return null
  }

  private fun cursorRejection(storedCursor: ByteString?, cursorSnapshot: String?): CursorUpdate? = when {
    storedCursor != null && !storedCursor.isUtf8() -> CursorUpdate.CURSOR_NOT_UTF8
    storedCursor != cursorSnapshot?.encodeUtf8() -> CursorUpdate.SNAPSHOT_STALE
    else -> null
  }

  private fun rangeEndRejection(partition: DbRunPartition, rangeEndSnapshot: String?): CursorUpdate? {
    val storedEnd = partition.pkey_range_end
    return when {
      !supportsRangeEndEdit(partition.backfill_run.registered_backfill.unit) -> CursorUpdate.RANGE_END_NOT_EDITABLE
      // Unbounded clients (including S3) do not necessarily honor an end in batch requests.
      storedEnd == null || !storedEnd.isUtf8() -> CursorUpdate.RANGE_END_NOT_EDITABLE
      storedEnd != rangeEndSnapshot?.encodeUtf8() -> CursorUpdate.SNAPSHOT_STALE
      else -> null
    }
  }

  private fun applyEdit(partition: DbRunPartition, edit: PartitionEdit): List<String> {
    val changes = mutableListOf<String>()
    val oldCursor = partition.pkey_cursor
    val newCursor = edit.newCursor?.encodeUtf8()
    if (newCursor != null && newCursor != oldCursor) {
      partition.pkey_cursor = newCursor
      changes += "cursor ${oldCursor?.utf8().forLog()} -> ${edit.newCursor.forLog()}"
    }
    val oldEnd = partition.pkey_range_end
    val newEnd = edit.newRangeEnd?.encodeUtf8()
    if (newEnd != null && newEnd != oldEnd) {
      partition.pkey_range_end = newEnd
      // Completed and partial totals both describe the previous range. Recount the edited range
      // on the next lease without changing the history of records already processed.
      partition.precomputing_done = false
      partition.precomputing_pkey_cursor = null
      partition.computed_scanned_record_count = 0
      partition.computed_matching_record_count = 0
      changes += "range end ${oldEnd?.utf8().forLog()} -> ${edit.newRangeEnd.forLog()} (recount restarted)"
    }
    return changes
  }

  private fun ByteString.isUtf8() = utf8().encodeUtf8() == this

  // Four logged keys must fit the 8192-byte event log message.
  private fun String?.forLog() = this?.take(500)

  private data class PartitionEdit(
    val cursorSnapshot: String?,
    val newCursor: String?,
    val newRangeEnd: String?,
    val rangeEndSnapshot: String?,
  )

  private enum class CursorUpdate { UPDATED, SNAPSHOT_STALE, CURSOR_NOT_UTF8, NOT_PAUSED, LEASE_ACTIVE, RANGE_END_NOT_EDITABLE }

  private fun redirectToBackfillPage(id: Long): Response<ResponseBody> {
    return Response(
      body = "go to ${BackfillShowAction.path(id)}".toResponseBody(),
      statusCode = 303,
      headers = Headers.headersOf("Location", BackfillShowAction.path(id)),
    )
  }

  companion object {
    private const val PATH = "/api/backfill/{id}/partitions/{partitionId}/cursor"

    // Lowercased BackfillUnit display names registered by the DynamoDB ("Segments") and S3 ("Bytes") clients.
    private val UNITS_WITHOUT_KEY_RANGE = setOf("segments", "bytes")

    /** A missing unit is allowed: older Kotlin clients and other client libraries do not send one. */
    internal fun supportsRangeEndEdit(unit: String?) = unit?.lowercase() !in UNITS_WITHOUT_KEY_RANGE

    fun path(id: Long, partitionId: Long) = PATH
      .replace("{id}", id.toString())
      .replace("{partitionId}", partitionId.toString())
  }
}
