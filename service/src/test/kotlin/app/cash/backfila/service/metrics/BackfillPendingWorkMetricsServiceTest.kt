package app.cash.backfila.service.metrics

import app.cash.backfila.BackfilaTestingModule
import app.cash.backfila.client.Connectors
import app.cash.backfila.dashboard.GetStalledBackfillsAction
import app.cash.backfila.protos.clientservice.KeyRange
import app.cash.backfila.service.persistence.BackfilaDb
import app.cash.backfila.service.persistence.BackfillState
import app.cash.backfila.service.persistence.DbBackfillRun
import app.cash.backfila.service.persistence.DbRegisteredBackfill
import app.cash.backfila.service.persistence.DbRunPartition
import app.cash.backfila.service.persistence.DbService
import com.fasterxml.jackson.databind.ObjectMapper
import com.google.inject.Module
import com.google.inject.util.Modules
import io.prometheus.client.CollectorRegistry
import jakarta.inject.Inject
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import misk.hibernate.Query
import misk.hibernate.Session
import misk.hibernate.Transacter
import misk.hibernate.load
import misk.inject.KAbstractModule
import misk.metrics.v2.Metrics
import misk.security.authz.AccessControlModule
import misk.security.authz.FakeCallerAuthenticator
import misk.security.authz.MiskCallerAuthenticator
import misk.testing.MiskTest
import misk.testing.MiskTestModule
import misk.time.FakeClock
import misk.web.WebActionModule
import misk.web.WebServerTestingModule
import misk.web.jetty.JettyService
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.ByteString.Companion.encodeUtf8
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@MiskTest(startService = true)
internal class BackfillPendingWorkMetricsServiceTest {
  @Suppress("unused")
  @MiskTestModule
  val module: Module = Modules.combine(
    BackfilaTestingModule(seedCaller = false),
    object : KAbstractModule() {
      override fun configure() {
        install(WebServerTestingModule())
        install(AccessControlModule())
        multibind<MiskCallerAuthenticator>().to<FakeCallerAuthenticator>()
        install(WebActionModule.create<GetStalledBackfillsAction>())
      }
    },
  )

  @Inject @BackfilaDb
  lateinit var transacter: Transacter

  @Inject lateinit var reader: BackfillProgressReader

  @Inject lateinit var queryFactory: Query.Factory

  @Inject lateinit var jetty: JettyService

  @Inject lateinit var serverClock: FakeClock

  private val now = Instant.parse("2026-12-01T00:30:00Z")
  private val stale = now.minusSeconds(1_200)
  private val recent = now.minusSeconds(300)
  private val clock = Clock.fixed(now, ZoneOffset.UTC)
  private val registry = CollectorRegistry()
  private val publisher by lazy { BackfillPendingWorkMetricsService(reader, Metrics.factory(registry), clock) }

  @BeforeEach
  fun setClock() = serverClock.setNow(now)

  @Test
  fun `finds stalled partitions independently of runners across services and phases`() {
    val staleRunId = transacter.transaction { session ->
      val staleRun = session.saveRun("maps")
      session.savePartition(staleRun, "stale", precomputeSince = stale, executionSince = stale)
      session.savePartition(staleRun, "recent", precomputeSince = recent, executionSince = recent)
      val otherRun = session.saveRun("payments")
      session.savePartition(otherRun, "recent", precomputeSince = recent)
      val completed = session.saveRun("completed", BackfillState.COMPLETE)
      session.savePartition(completed, "stale", precomputeSince = stale)
      val paused = session.saveRun("paused", BackfillState.PAUSED)
      session.savePartition(paused, "stale", precomputeSince = stale)
      val cancelled = session.saveRun("cancelled", BackfillState.CANCELLED)
      session.savePartition(cancelled, "stale", precomputeSince = stale)
      val dryRun = session.saveRun("dry-run", dryRun = true)
      session.savePartition(dryRun, "stale", precomputeSince = stale)
      val deleted = session.saveRun("deleted").apply { deleted_at = now }
      session.savePartition(deleted, "stale", precomputeSince = stale)
      session.savePartition(otherRun, "complete", precomputeSince = stale, state = BackfillState.COMPLETE)
      staleRun.id.id
    }

    // The test module has no scheduler. Both collector instances read the same durable state.
    publisher.runOneIteration()
    assertThat(metric("backfill_runs_with_pending_work", "precompute")).isEqualTo(2.0)
    assertThat(metric("backfill_runs_with_pending_work", "execution")).isEqualTo(1.0)
    assertThat(metric("backfill_runs_with_stalled_work", "precompute")).isEqualTo(1.0)
    assertThat(metric("backfill_runs_with_stalled_work", "execution")).isEqualTo(1.0)
    assertThat(metric("backfill_oldest_pending_work_age_seconds", "execution")).isEqualTo(1_200.0)
    assertThat(metric("backfill_progress_scan_success")).isEqualTo(1.0)
    assertThat(registry.metricFamilySamples().toList().flatMap { it.samples }).hasSize(7)

    val restartedRegistry = CollectorRegistry()
    BackfillPendingWorkMetricsService(reader, Metrics.factory(restartedRegistry), clock).runOneIteration()
    assertThat(metric("backfill_runs_with_stalled_work", "execution", restartedRegistry)).isEqualTo(1.0)

    val result = GetStalledBackfillsAction(reader, clock).stalled()
    assertThat(result.next_after_partition_id).isNull()
    assertThat(result.stalled_partitions.map { it.phase }).containsExactly("precompute", "execution")
    result.stalled_partitions.forEach {
      assertThat(it.run_id).isEqualTo(staleRunId)
      assertThat(it.run_path).isEqualTo("/backfills/$staleRunId")
      assertThat(it.service).isEqualTo("maps")
      assertThat(it.partition_name).isEqualTo("stale")
      assertThat(it.idle_seconds).isEqualTo(1_200)
    }
  }

  @Test
  fun `leases and repeated split activity do not reset the phase clock`() {
    val ids = transacter.transaction { session ->
      val run = session.saveRun("maps")
      val partition = session.savePartition(run, "shard", precomputeSince = stale)
      partition.updateCheckpoints(stale) { partition.computed_matching_record_count = 8 }
      run.id to partition.id
    }

    transacter.transaction { session ->
      val partition = session.load(ids.second)
      partition.lease_expires_at = now.plusSeconds(300)
      partition.updateCheckpoints(now) {}
    }
    publisher.runOneIteration()
    assertThat(metric("backfill_runs_with_stalled_work", "precompute")).isEqualTo(1.0)
    assertThat(metric("backfill_runs_with_stalled_work", "execution")).isEqualTo(1.0)

    transacter.transaction { session ->
      val partition = session.load(ids.second)
      partition.updateCheckpoints(now, partialExecutionAt = recent) {}
      partition.updateCheckpoints(now.plusSeconds(60), partialExecutionAt = recent) {}
      assertThat(partition.pkey_cursor).isNull()
      assertThat(partition.execution_idle_since).isEqualTo(recent)
      assertThat(partition.precompute_idle_since).isEqualTo(stale)
    }
    publisher.runOneIteration()
    assertThat(metric("backfill_runs_with_stalled_work", "execution")).isEqualTo(0.0)
    assertThat(metric("backfill_oldest_pending_work_age_seconds", "execution")).isEqualTo(300.0)

    transacter.transaction { session ->
      val partition = session.load(ids.second)
      partition.updateCheckpoints(now) {
        partition.pkey_cursor = "8".encodeUtf8()
        partition.backfilled_matching_record_count = 8
      }
      assertThat(partition.execution_idle_since).isNull()
      partition.updateCheckpoints(now) { partition.precomputing_done = true }
      assertThat(partition.precompute_idle_since).isNull()
      assertThat(partition.execution_idle_since).isEqualTo(now)
    }
    publisher.runOneIteration()
    assertThat(metric("backfill_runs_with_pending_work", "precompute")).isEqualTo(0.0)
    assertThat(metric("backfill_runs_with_pending_work", "execution")).isEqualTo(1.0)
    assertThat(metric("backfill_oldest_pending_work_age_seconds", "execution")).isEqualTo(0.0)
  }

  @Test
  fun `legacy rows use the latest row timestamp and resume resets old phase clocks`() {
    val (runId, partitionId) = transacter.transaction { session ->
      val run = session.saveRun("legacy")
      val partition = session.savePartition(run, "shard")
      run.id to partition.id
    }
    val initial = reader.readPage(0, 10).pending.single()
    assertThat(initial.precomputeIdleSince).isNotNull()
    assertThat(initial.executionIdleSince).isNull()
    val legacyClock = Clock.fixed(checkNotNull(initial.precomputeIdleSince).plusSeconds(901), ZoneOffset.UTC)
    BackfillPendingWorkMetricsService(reader, Metrics.factory(registry), legacyClock).runOneIteration()
    assertThat(metric("backfill_runs_with_stalled_work", "precompute")).isEqualTo(1.0)

    transacter.transaction { session ->
      session.load(partitionId).precompute_idle_since = stale
    }
    transacter.transaction { session ->
      session.load(runId).setState(session, queryFactory, BackfillState.PAUSED)
    }
    assertThat(reader.readPage(0, 10).pending).isEmpty()
    transacter.transaction { session ->
      session.load(runId).setState(session, queryFactory, BackfillState.RUNNING)
    }
    transacter.transaction { session ->
      assertThat(session.load(partitionId).precompute_idle_since).isNull()
    }
    val resumed = reader.readPage(0, 10).pending.single()
    assertThat(resumed.precomputeIdleSince).isAfter(stale)

    // Use the database's resume time so this test does not depend on the host clock.
    val resumeClock = Clock.fixed(checkNotNull(resumed.precomputeIdleSince).plusSeconds(60), ZoneOffset.UTC)
    val resumeRegistry = CollectorRegistry()
    BackfillPendingWorkMetricsService(reader, Metrics.factory(resumeRegistry), resumeClock).runOneIteration()
    assertThat(metric("backfill_runs_with_stalled_work", "precompute", resumeRegistry)).isEqualTo(0.0)
  }

  @Test
  fun `capped and failed scans clear the previous snapshot and recover`() {
    transacter.transaction { session ->
      val run = session.saveRun("maps")
      session.savePartition(run, "one", precomputeSince = stale)
      session.savePartition(run, "two", precomputeSince = recent)
    }
    publisher.collect(reader::readPage, 2)
    assertThat(metric("backfill_runs_with_stalled_work", "precompute")).isEqualTo(1.0)

    publisher.collect(reader::readPage, 1)
    assertThat(metric("backfill_progress_scan_success")).isEqualTo(0.0)
    assertThat(metric("backfill_runs_with_stalled_work", "precompute")).isNull()

    publisher.runOneIteration()
    assertThat(metric("backfill_progress_scan_success")).isEqualTo(1.0)
    publisher.collect({ _, _ -> error("reader unavailable") }, 2)
    assertThat(metric("backfill_progress_scan_success")).isEqualTo(0.0)
    assertThat(metric("backfill_runs_with_pending_work", "precompute")).isNull()
  }

  @Test
  fun `stalled run links require dashboard user access and paginate bounded candidates`() {
    val runId = transacter.transaction { session ->
      val run = session.saveRun("maps")
      repeat(100) { session.savePartition(run, "fresh-$it", precomputeSince = recent) }
      session.savePartition(run, "stale", precomputeSince = stale)
      run.id.id
    }
    val client = OkHttpClient()
    val url = checkNotNull(jetty.httpServerUrl.resolve("/backfill-progress/stalled"))
    val request = Request.Builder().url(url).build()
    client.newCall(request).execute().use { assertThat(it.code).isEqualTo(401) }

    val authenticated = request.newBuilder().header(FakeCallerAuthenticator.USER_HEADER, "operator").build()
    client.newCall(authenticated).execute().use { assertThat(it.code).isEqualTo(403) }

    val dashboardUser = authenticated.newBuilder().header(FakeCallerAuthenticator.CAPABILITIES_HEADER, "users").build()
    val cursor = client.newCall(dashboardUser).execute().use {
      assertThat(it.code).isEqualTo(200)
      val page = ObjectMapper().readTree(checkNotNull(it.body).string())
      assertThat(page.get("stalled_partitions").size()).isZero()
      page.get("next_after_partition_id").asLong()
    }
    val nextUrl = url.newBuilder().addQueryParameter("after_partition_id", cursor.toString()).build()
    client.newCall(dashboardUser.newBuilder().url(nextUrl).build()).execute().use {
      assertThat(it.code).isEqualTo(200)
      val page = ObjectMapper().readTree(checkNotNull(it.body).string())
      val stalled = page.get("stalled_partitions").single()
      assertThat(stalled.get("run_path").asText()).isEqualTo("/backfills/$runId")
      assertThat(stalled.get("partition_name").asText()).isEqualTo("stale")
    }
  }

  private fun metric(name: String, phase: String? = null, from: CollectorRegistry = registry): Double? =
    if (phase == null) from.getSampleValue(name) else from.getSampleValue(name, arrayOf("phase"), arrayOf(phase))

  private fun Session.saveRun(
    serviceName: String,
    state: BackfillState = BackfillState.RUNNING,
    dryRun: Boolean = false,
  ): DbBackfillRun {
    val service = DbService(serviceName, Connectors.ENVOY, null, null, "default", null).also { save(it) }
    val registration = DbRegisteredBackfill(service.id, "Mapping", emptyList(), null, null, false, null).also { save(it) }
    return DbBackfillRun(service.id, registration.id, emptyMap(), state, null, 100, 100, 1, null, dryRun, 0)
      .also { save(it) }
  }

  private fun Session.savePartition(
    run: DbBackfillRun,
    name: String,
    precomputeSince: Instant? = null,
    executionSince: Instant? = null,
    state: BackfillState = BackfillState.RUNNING,
  ): DbRunPartition = DbRunPartition(run.id, name, KeyRange(null, null), state, null).also {
    it.precompute_idle_since = precomputeSince
    it.execution_idle_since = executionSince
    if (executionSince != null) it.computed_matching_record_count = 8
    save(it)
  }
}
