package dev.bpmcrafters.processengine.worker.quarkus.deploymentresource

import dev.bpmcrafters.processengineapi.quarkus.lifecycle.ProcessApplicationInfrastructureReadyEvent
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.QuarkusProcessApplicationLifecycleDriver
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
    @Observes @Priority(QuarkusProcessApplicationLifecycleDriver.STARTUP_PRIORITY + 1) event: StartupEvent,
    config: DeploymentConfig,
    deployment: ProcessDeployment
  ) {
    deployOnce(config, deployment)
  }

  private fun deployOnce(config: DeploymentConfig, deployment: ProcessDeployment) {
    if (config.enabled() && attempted.compareAndSet(false, true)) deployment.deployResources()
  }
}
