package app.cash.backfila.service.metrics

import app.cash.backfila.service.persistence.BackfilaDb
import app.cash.backfila.service.persistence.executionWorkPending
import jakarta.inject.Inject
import java.sql.ResultSet
import java.time.Instant
import misk.hibernate.Transacter

internal enum class BackfillPhase(val label: String) {
  PRECOMPUTE("precompute"),
  EXECUTION("execution"),
}

internal data class PendingPartition(
  val partitionId: Long,
  val partitionName: String,
  val runId: Long,
  val service: String,
  val variant: String,
  val backfillName: String,
  val precomputeIdleSince: Instant?,
  val executionIdleSince: Instant?,
) {
  fun idleSince(phase: BackfillPhase) = when (phase) {
    BackfillPhase.PRECOMPUTE -> precomputeIdleSince
    BackfillPhase.EXECUTION -> executionIdleSince
  }
}

internal data class BackfillProgressPage(
  val pending: List<PendingPartition>,
  val rowsRead: Int,
  val lastPartitionId: Long,
)

internal class BackfillProgressReader @Inject constructor(@BackfilaDb private val transacter: Transacter) {
  fun readPage(afterPartitionId: Long, limit: Int): BackfillProgressPage = transacter.transaction { session ->
    session.hibernateSession.doReturningWork { connection ->
      connection.prepareStatement(PAGE_QUERY).use { statement ->
        statement.setLong(1, afterPartitionId)
        statement.setInt(2, limit)
        statement.queryTimeout = 2
        statement.executeQuery().use { rows ->
          var lastId = afterPartitionId
          var count = 0
          val pending = buildList {
            while (rows.next()) {
              count++
              lastId = rows.getLong("partition_id")
              rows.pendingPartition(lastId)?.let(::add)
            }
          }
          BackfillProgressPage(pending, count, lastId)
        }
      }
    }
  }

  private fun ResultSet.pendingPartition(partitionId: Long): PendingPartition? {
    val runId = getLong("run_id")
    if (wasNull()) return null

    val computed = getBoolean("precomputing_done")
    val executionPending = executionWorkPending(
      computed,
      getLong("computed_matching_record_count"),
      getLong("backfilled_matching_record_count"),
    )
    // Older rows lack phase clocks. Any row update is a conservative lower bound on their idle age.
    val legacyIdleSince = getTimestamp("legacy_idle_since").toInstant()
    return PendingPartition(
      partitionId = partitionId,
      partitionName = getString("partition_name"),
      runId = runId,
      service = checkNotNull(getString("registry_name")),
      variant = checkNotNull(getString("variant")),
      backfillName = checkNotNull(getString("name")),
      precomputeIdleSince = if (computed) null else getTimestamp("precompute_idle_since")?.toInstant() ?: legacyIdleSince,
      executionIdleSince = if (executionPending) getTimestamp("execution_idle_since")?.toInstant() ?: legacyIdleSince else null,
    )
  }

  companion object {
    // Keep ineligible rows in the page so LIMIT bounds all indexed candidates, including dry runs.
    internal val PAGE_QUERY = """
      SELECT /*+ MAX_EXECUTION_TIME(1000) */ p.id AS partition_id, p.partition_name, r.id AS run_id,
        s.registry_name, s.variant, b.name, p.precomputing_done, p.computed_matching_record_count,
        p.backfilled_matching_record_count, p.precompute_idle_since, p.execution_idle_since,
        GREATEST(p.updated_at, r.updated_at) AS legacy_idle_since
      FROM run_partitions p FORCE INDEX (idx_run_state_id)
      LEFT JOIN backfill_runs r FORCE INDEX (PRIMARY) ON r.id = p.backfill_run_id
        AND r.state = 'RUNNING' AND r.dry_run = 0 AND r.deleted_at IS NULL
      LEFT JOIN services s ON s.id = r.service_id
      LEFT JOIN registered_backfills b ON b.id = r.registered_backfill_id
      WHERE p.run_state = 'RUNNING' AND p.id > ?
      ORDER BY p.id
      LIMIT ?
    """.trimIndent()
  }
}
