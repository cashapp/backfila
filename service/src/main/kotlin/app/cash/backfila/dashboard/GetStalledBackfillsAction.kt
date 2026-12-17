package app.cash.backfila.dashboard

import app.cash.backfila.service.metrics.BackfillPhase
import app.cash.backfila.service.metrics.BackfillProgressReader
import app.cash.backfila.service.metrics.STALL_SECONDS
import app.cash.backfila.service.metrics.idleAgeSeconds
import app.cash.backfila.ui.pages.BackfillShowAction
import jakarta.inject.Inject
import java.time.Clock
import misk.exceptions.BadRequestException
import misk.security.authz.Authenticated
import misk.web.Get
import misk.web.QueryParam
import misk.web.ResponseContentType
import misk.web.actions.WebAction
import misk.web.mediatype.MediaTypes

internal data class StalledBackfillPartition(
  val run_id: Long,
  val run_path: String,
  val service: String,
  val variant: String,
  val backfill_name: String,
  val partition_name: String,
  val phase: String,
  val idle_seconds: Long,
)

internal data class StalledBackfillsResponse(
  val stalled_partitions: List<StalledBackfillPartition>,
  val next_after_partition_id: Long?,
)

internal class GetStalledBackfillsAction @Inject constructor(
  private val reader: BackfillProgressReader,
  private val clock: Clock,
) : WebAction {
  @Get("/backfill-progress/stalled")
  @ResponseContentType(MediaTypes.APPLICATION_JSON)
  @Authenticated(capabilities = ["users"])
  fun stalled(@QueryParam after_partition_id: Long? = null): StalledBackfillsResponse {
    val afterId = after_partition_id ?: 0L
    if (afterId < 0) throw BadRequestException("after_partition_id must be nonnegative")
    val page = reader.readPage(afterId, PAGE_SIZE)
    val now = clock.instant()
    val stalled = page.pending.flatMap { partition ->
      BackfillPhase.entries.mapNotNull { phase ->
        val idleSeconds = partition.idleSince(phase)?.let { idleAgeSeconds(it, now) } ?: return@mapNotNull null
        if (idleSeconds < STALL_SECONDS) return@mapNotNull null
        StalledBackfillPartition(
          run_id = partition.runId,
          run_path = BackfillShowAction.path(partition.runId),
          service = partition.service,
          variant = partition.variant,
          backfill_name = partition.backfillName,
          partition_name = partition.partitionName,
          phase = phase.label,
          idle_seconds = idleSeconds,
        )
      }
    }
    return StalledBackfillsResponse(stalled, page.lastPartitionId.takeIf { page.rowsRead == PAGE_SIZE })
  }

  private companion object {
    const val PAGE_SIZE = 100
  }
}
