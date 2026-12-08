package app.cash.backfila.service.metrics

import app.cash.backfila.BackfilaTestingModule
import app.cash.backfila.client.Connectors
import app.cash.backfila.protos.clientservice.KeyRange
import app.cash.backfila.service.persistence.BackfilaDb
import app.cash.backfila.service.persistence.BackfillState
import app.cash.backfila.service.persistence.DbBackfillRun
import app.cash.backfila.service.persistence.DbRegisteredBackfill
import app.cash.backfila.service.persistence.DbRunPartition
import app.cash.backfila.service.persistence.DbService
import com.google.inject.Module
import io.prometheus.client.CollectorRegistry
import jakarta.inject.Inject
import java.time.Instant
import misk.hibernate.Session
import misk.hibernate.Transacter
import misk.hibernate.load
import misk.metrics.v2.Metrics
import misk.testing.MiskTest
import misk.testing.MiskTestModule
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

@MiskTest(startService = true)
internal class BackfillPendingWorkMetricsServiceTest {
  @Suppress("unused")
  @MiskTestModule
  val module: Module = BackfilaTestingModule()

  @Inject @BackfilaDb
  lateinit var transacter: Transacter

  private val registry = CollectorRegistry()
  private val target = PendingWorkTarget("maps", "default", "LocationMappingBackfill")
  private val publisher by lazy { BackfillPendingWorkMetricsService(transacter, Metrics.factory(registry), target) }

  @Test
  fun `persisted progress reports pending work without a runner`() {
    val partitions = transacter.transaction { session ->
      val service = session.saveService(target.service, target.variant)
      val registration = session.saveRegistration(service, target.backfillName)
      val run = session.saveRun(registration)
      (1..2).map { shard ->
        DbRunPartition(run.id, "shard-$shard", KeyRange(null, null), run.state, null).apply {
          precomputing_done = true
          computed_matching_record_count = 120
          backfilled_matching_record_count = 80
          session.save(this)
        }.id
      }
    }

    // BackfilaTestingModule has no runner scheduler. Persisted progress stays visible on each refresh.
    assertThat(refreshAndReadGauge()).isEqualTo(1.0)
    assertThat(refreshAndReadGauge()).isEqualTo(1.0)

    transacter.transaction { session ->
      partitions.forEach { session.load(it).backfilled_matching_record_count = 120 }
    }
    assertThat(refreshAndReadGauge()).isEqualTo(0.0)

    transacter.transaction { session ->
      session.load(partitions.first()).precomputing_done = false
    }
    assertThat(refreshAndReadGauge()).isEqualTo(1.0)
  }

  @Test
  fun `counts only running live work for the exact registration`() {
    transacter.transaction { session ->
      val service = session.saveService(target.service, target.variant)
      val registration = session.saveRegistration(service, target.backfillName)
      val otherService = session.saveService("other", target.variant)
      val otherVariant = session.saveService(target.service, "other")
      val excludedRuns = listOf(
        session.saveRun(registration, state = BackfillState.PAUSED),
        session.saveRun(registration, state = BackfillState.COMPLETE),
        session.saveRun(registration, state = BackfillState.CANCELLED),
        session.saveRun(registration, dryRun = true),
        session.saveRun(registration).apply { deleted_at = Instant.ofEpochSecond(1) },
        session.saveRun(session.saveRegistration(service, "Other${target.backfillName}")),
        session.saveRun(session.saveRegistration(otherService, target.backfillName)),
        session.saveRun(session.saveRegistration(otherVariant, target.backfillName)),
      )
      excludedRuns.forEach { run ->
        session.save(DbRunPartition(run.id, "shard", KeyRange(null, null), BackfillState.RUNNING, null))
      }

      val activeRun = session.saveRun(registration)
      session.save(DbRunPartition(activeRun.id, "complete", KeyRange(null, null), BackfillState.COMPLETE, null))
    }

    assertThat(refreshAndReadGauge()).isEqualTo(0.0)
  }

  private fun refreshAndReadGauge(): Double {
    publisher.runOneIteration()
    val sample = registry.metricFamilySamples().toList().single().samples.single()
    assertThat(sample.name).isEqualTo("backfill_runs_with_pending_work")
    assertThat(sample.labelNames).containsExactly("backfill_service", "backfill_variant", "backfill_name")
    assertThat(sample.labelValues).containsExactly(target.service, target.variant, target.backfillName)
    return sample.value
  }

  private fun Session.saveService(name: String, variant: String) =
    DbService(name, Connectors.ENVOY, null, null, variant, null).also { save(it) }

  private fun Session.saveRegistration(service: DbService, name: String) =
    DbRegisteredBackfill(service.id, name, emptyList(), null, null, false, null).also { save(it) }

  private fun Session.saveRun(
    registration: DbRegisteredBackfill,
    state: BackfillState = BackfillState.RUNNING,
    dryRun: Boolean = false,
  ) = DbBackfillRun(
    registration.service_id, registration.id, emptyMap(), state, null, 100, 100, 1, null, dryRun, 0,
  ).also { save(it) }
}
