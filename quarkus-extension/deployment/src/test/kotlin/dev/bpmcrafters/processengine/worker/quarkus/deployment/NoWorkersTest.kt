package dev.bpmcrafters.processengine.worker.quarkus.deployment

import dev.bpmcrafters.processengine.worker.quarkus.WorkerConfig
import dev.bpmcrafters.processengineapi.task.ServiceTaskCompletionApi
import dev.bpmcrafters.processengineapi.task.TaskSubscriptionApi
import io.quarkus.test.QuarkusExtensionTest
import jakarta.enterprise.inject.Produces
import jakarta.inject.Inject
import jakarta.inject.Singleton
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension

class NoWorkersTest {
  companion object {
    @JvmField
    @RegisterExtension
    val APP = QuarkusExtensionTest().withApplicationRoot { it.addClass(UnusedClients::class.java) }
  }

  @Inject
  lateinit var config: WorkerConfig
  @Test
  fun startsWithoutInstantiatingEngineClientsWhenNoWorkersExist() {
    assertThat(config.enabled()).isTrue()
    assertThat(config.registerProcessWorkers()).isTrue()
    assertThat(config.completeTasksBeforeCommit()).isFalse()
    assertThat(config.removeTaskResultOnCompletion()).isTrue()
    assertThat(config.tenantId()).isEmpty()
  }

  @Singleton
  class UnusedClients {
    @Produces
    fun subscriptions(): TaskSubscriptionApi = error("Unused subscription producer was invoked")

    @Produces
    fun completions(): ServiceTaskCompletionApi = error("Unused completion producer was invoked")
  }
}
