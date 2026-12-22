package dev.bpmcrafters.processengine.worker.quarkus.deployment

import dev.bpmcrafters.processengine.worker.quarkus.WorkerConfig
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycle
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase
import dev.bpmcrafters.processengineapi.task.ServiceTaskCompletionApi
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
    val APP = QuarkusExtensionTest().withApplicationRoot { it.addClass(UnusedCompletionClient::class.java) }
  }

  @Inject
  lateinit var config: WorkerConfig
  @Inject
  lateinit var lifecycle: ProcessApplicationLifecycle

  @Test
  fun startsWithoutSubscriptionClientOrResolvingCompletionWhenNoWorkersExist() {
    assertThat(lifecycle.getPhase()).isEqualTo(ProcessApplicationPhase.NOT_STARTED)
    assertThat(config.enabled()).isTrue()
    assertThat(config.registerProcessWorkers()).isTrue()
    assertThat(config.completeTasksBeforeCommit()).isFalse()
    assertThat(config.removeTaskResultOnCompletion()).isTrue()
    assertThat(config.tenantId()).isEmpty()
  }

  @Singleton
  class UnusedCompletionClient {
    @Produces
    fun completions(): ServiceTaskCompletionApi = error("Unused completion producer was invoked")
  }
}
