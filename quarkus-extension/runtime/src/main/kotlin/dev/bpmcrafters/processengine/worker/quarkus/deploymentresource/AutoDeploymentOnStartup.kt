package dev.bpmcrafters.processengine.worker.quarkus.deploymentresource

import dev.bpmcrafters.processengineapi.quarkus.lifecycle.ProcessApplicationInfrastructureReadyEvent
import io.quarkus.runtime.StartupEvent
import jakarta.annotation.Priority
import jakarta.enterprise.event.Observes
import jakarta.inject.Singleton
import java.util.concurrent.atomic.AtomicBoolean

@Singleton
class AutoDeploymentOnStartup {
  private val attempted = AtomicBoolean()

  fun infrastructureReady(@Observes event: ProcessApplicationInfrastructureReadyEvent, config: DeploymentConfig, deployment: ProcessDeployment) {
    deployOnce(config, deployment)
  }

  fun start(
    // Let infrastructure-ready trigger deployment first when the lifecycle is active.
    @Observes @Priority(Int.MAX_VALUE) event: StartupEvent,
    config: DeploymentConfig,
    deployment: ProcessDeployment
  ) {
    deployOnce(config, deployment)
  }

  private fun deployOnce(config: DeploymentConfig, deployment: ProcessDeployment) {
    if (config.enabled() && attempted.compareAndSet(false, true)) deployment.deployResources()
  }
}
