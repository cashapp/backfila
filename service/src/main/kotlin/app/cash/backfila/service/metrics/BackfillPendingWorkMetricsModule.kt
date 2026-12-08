package app.cash.backfila.service.metrics

import misk.ReadyService
import misk.ServiceModule
import misk.inject.KAbstractModule

/** Exports pending work for one exact backfill registration. Install alongside BackfilaServiceModule. */
class BackfillPendingWorkMetricsModule(
  private val service: String,
  private val variant: String,
  private val backfillName: String,
) : KAbstractModule() {
  override fun configure() {
    bind<PendingWorkTarget>().toInstance(PendingWorkTarget(service, variant, backfillName))
    install(ServiceModule<BackfillPendingWorkMetricsService>().dependsOn<ReadyService>())
  }
}

internal data class PendingWorkTarget(val service: String, val variant: String, val backfillName: String)
