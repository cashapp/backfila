package app.cash.backfila.service.metrics

import com.google.common.util.concurrent.AbstractScheduledService
import jakarta.inject.Inject
import jakarta.inject.Singleton
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import misk.logging.getLogger
import misk.metrics.v2.Metrics

@Singleton
internal class BackfillPendingWorkMetricsService @Inject constructor(
  private val reader: BackfillProgressReader,
  metrics: Metrics,
  private val clock: Clock,
) : AbstractScheduledService() {
  private val pendingRuns = metrics.gauge(
    name = "backfill_runs_with_pending_work",
    help = "Running non-dry-run backfills with pending work",
    labelNames = listOf("phase"),
  )
  private val stalledRuns = metrics.gauge(
    name = "backfill_runs_with_stalled_work",
    help = "Running non-dry-run backfills with pending work and no progress for at least 15 minutes",
    labelNames = listOf("phase"),
  )
  private val oldestPendingWorkAge = metrics.gauge(
    name = "backfill_oldest_pending_work_age_seconds",
    help = "Longest time since pending work began or last made progress",
    labelNames = listOf("phase"),
  )
  private val scanSucceeded = metrics.gauge(
    name = "backfill_progress_scan_success",
    help = "Whether the last backfill progress scan completed within its budget",
  )

  override fun scheduler(): Scheduler = Scheduler.newFixedDelaySchedule(0, 1, TimeUnit.MINUTES)

  public override fun runOneIteration() = collect(reader::readPage, MAX_PARTITIONS)

  internal fun collect(readPage: (Long, Int) -> BackfillProgressPage, partitionLimit: Int) {
    try {
      val started = TimeSource.Monotonic.markNow()
      val now = clock.instant()
      val perPhase = BackfillPhase.entries.associateWith { PhaseCounts() }
      var afterId = 0L
      var rowsRead = 0
      do {
        check(started.elapsedNow() < 5.seconds) { "Backfill progress scan exceeded its time budget" }
        val limit = minOf(PAGE_SIZE, partitionLimit - rowsRead + 1)
        val page = readPage(afterId, limit)
        rowsRead += page.rowsRead
        check(rowsRead <= partitionLimit) { "Backfill progress scan exceeded its partition budget" }
        for (partition in page.pending) {
          for ((phase, counts) in perPhase) {
            val since = partition.idleSince(phase) ?: continue
            val age = idleAgeSeconds(since, now)
            counts.pending += partition.runId
            if (age >= STALL_SECONDS) counts.stalled += partition.runId
            counts.oldestAge = maxOf(counts.oldestAge, age)
          }
        }
        afterId = page.lastPartitionId
      } while (page.rowsRead == limit)
      check(started.elapsedNow() < 5.seconds) { "Backfill progress scan exceeded its time budget" }

      for ((phase, counts) in perPhase) {
        pendingRuns.labels(phase.label).set(counts.pending.size.toDouble())
        stalledRuns.labels(phase.label).set(counts.stalled.size.toDouble())
        oldestPendingWorkAge.labels(phase.label).set(counts.oldestAge.toDouble())
      }
      scanSucceeded.set(1.0)
    } catch (e: Exception) {
      scanSucceeded.set(0.0)
      pendingRuns.clear()
      stalledRuns.clear()
      oldestPendingWorkAge.clear()
      logger.warn(e) { "Could not read pending backfill work" }
    }
  }

  private class PhaseCounts {
    val pending = mutableSetOf<Long>()
    val stalled = mutableSetOf<Long>()
    var oldestAge = 0L
  }

  private companion object {
    const val PAGE_SIZE = 500
    const val MAX_PARTITIONS = 10_000
    val logger = getLogger<BackfillPendingWorkMetricsService>()
  }
}

internal const val STALL_SECONDS = 15 * 60L

internal fun idleAgeSeconds(since: Instant, now: Instant) = Duration.between(since, now).seconds.coerceAtLeast(0)
