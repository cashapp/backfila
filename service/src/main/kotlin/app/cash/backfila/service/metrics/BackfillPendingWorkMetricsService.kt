package app.cash.backfila.service.metrics

import app.cash.backfila.service.persistence.BackfilaDb
import app.cash.backfila.service.persistence.BackfillState
import com.google.common.util.concurrent.AbstractScheduledService
import jakarta.inject.Inject
import jakarta.inject.Singleton
import java.util.concurrent.TimeUnit
import misk.hibernate.Transacter
import misk.logging.getLogger
import misk.metrics.v2.Metrics

@Singleton
internal class BackfillPendingWorkMetricsService @Inject constructor(
  @BackfilaDb private val transacter: Transacter,
  metrics: Metrics,
  private val target: PendingWorkTarget,
) : AbstractScheduledService() {
  private val labels = arrayOf(target.service, target.variant, target.backfillName)
  private val pendingRuns = metrics.gauge(
    name = "backfill_runs_with_pending_work",
    help = "Running non-dry-run backfills with unfinished precompute or pending matching records",
    labelNames = listOf("backfill_service", "backfill_variant", "backfill_name"),
  )

  override fun scheduler(): Scheduler = Scheduler.newFixedDelaySchedule(0, 1, TimeUnit.MINUTES)

  public override fun runOneIteration() {
    try {
      val count = transacter.transaction { session ->
        // Precompute counts are partial until precompute finishes. An unfinished scan is itself pending work.
        session.hibernateSession.createQuery(
          """
          select count(r.id)
          from DbBackfillRun r
          join r.service s
          join r.registered_backfill b
          where s.registry_name = :service and s.variant = :variant and b.name = :name
            and r.state = :running and r.dry_run = false and r.deleted_at is null
            and exists (
              select p.id from DbRunPartition p
              where p.backfill_run_id = r.id and p.run_state = :running
                and (p.precomputing_done = false or p.computed_matching_record_count > p.backfilled_matching_record_count)
            )
          """.trimIndent(),
          Long::class.javaObjectType,
        )
          .setParameter("service", target.service)
          .setParameter("variant", target.variant)
          .setParameter("name", target.backfillName)
          .setParameter("running", BackfillState.RUNNING)
          .setTimeout(5)
          .singleResult
      }
      pendingRuns.labels(*labels).set(count.toDouble())
    } catch (e: Exception) {
      pendingRuns.remove(*labels)
      logger.warn(e) { "Could not read pending backfill work for $target" }
    }
  }

  private companion object {
    val logger = getLogger<BackfillPendingWorkMetricsService>()
  }
}
