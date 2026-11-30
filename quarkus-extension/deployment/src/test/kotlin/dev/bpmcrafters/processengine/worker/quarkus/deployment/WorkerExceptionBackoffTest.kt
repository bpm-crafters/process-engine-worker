package dev.bpmcrafters.processengine.worker.quarkus.deployment

import dev.bpmcrafters.processengine.worker.FailJobException
import dev.bpmcrafters.processengine.worker.ProcessEngineWorker
import dev.bpmcrafters.processengineapi.task.FailTaskCmd
import dev.bpmcrafters.processengineapi.task.TaskInformation
import io.quarkus.test.QuarkusExtensionTest
import jakarta.inject.Inject
import jakarta.inject.Singleton
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.net.ConnectException
import java.time.Duration

class WorkerExceptionBackoffTest {
  companion object {
    @JvmField
    @RegisterExtension
    val APP = QuarkusExtensionTest()
      .withApplicationRoot {
        it.addClasses(
          Workers::class.java, WorkerExtensionTest.Engine::class.java, WorkerExtensionTest.RegistryProducer::class.java,
          WorkerExtensionTest.TestSubscription::class.java, WorkerExtensionTest.TestMetadata::class.java
        )
      }
      .withConfigurationResource("worker-exception-backoff.properties")
  }

  @Inject
  lateinit var engine: WorkerExtensionTest.Engine

  @Test
  fun preservesRetriesAndBacksOffForDirectException() {
    val failure = deliver("direct", "direct-with-retries", retries = 3)
    assertThat(failure.retryCount).isEqualTo(3)
    assertThat(failure.retryBackoff).isEqualTo(Duration.ofSeconds(10))
  }

  @Test
  fun preservesRetriesAndBacksOffForExceptionInsideANormalWrapper() {
    val failure = deliver("wrapped", "wrapped-with-retries", retries = 3)
    assertThat(failure.reason).isEqualTo("Service unavailable")
    assertThat(failure.retryCount).isEqualTo(3)
    assertThat(failure.retryBackoff).isEqualTo(Duration.ofSeconds(10))
  }

  @Test
  fun decrementsRetriesWithoutBackoffForUnconfiguredException() {
    val failure = deliver("unconfigured", "unconfigured-with-retries", retries = 3)
    assertThat(failure.retryCount).isEqualTo(2)
    assertThat(failure.retryBackoff).isNull()
  }

  @Test
  fun setsOneRetryWithBackoffWhenRetryMetadataIsAbsent() {
    val failure = deliver("direct", "direct-without-retries", retries = null)
    assertThat(failure.retryCount).isEqualTo(1)
    assertThat(failure.retryBackoff).isEqualTo(Duration.ofSeconds(10))
  }

  @Test
  fun preservesZeroRetriesForConfiguredException() {
    val failure = deliver("direct", "direct-with-zero-retries", retries = 0)
    assertThat(failure.retryCount).isZero()
    assertThat(failure.retryBackoff).isEqualTo(Duration.ofSeconds(10))
  }

  @Test
  fun explicitFailureOverridesBackoffForMatchingCause() {
    val failure = deliver("explicit", "explicit-with-retries", retries = 3)
    assertThat(failure.retryCount).isEqualTo(4)
    assertThat(failure.retryBackoff).isEqualTo(Duration.ofSeconds(30))
  }

  private fun deliver(topic: String, taskId: String, retries: Int?): FailTaskCmd {
    val metadata = buildMap {
      put("processInstanceId", "process")
      if (retries != null) put(TaskInformation.RETRIES, retries.toString())
    }
    engine.deliver(topic, TaskInformation(taskId, metadata), emptyMap())
    return engine.failures.getValue(taskId)
  }

  @Singleton
  class Workers {
    @ProcessEngineWorker(topic = "direct")
    @Throws(ConnectException::class)
    fun direct() {
      throw ConnectException("Connection refused")
    }

    @ProcessEngineWorker(topic = "wrapped")
    fun wrapped() {
      throw IllegalStateException("Service unavailable", ConnectException("Connection refused"))
    }

    @ProcessEngineWorker(topic = "unconfigured")
    fun unconfigured() {
      throw IllegalArgumentException("Bad request")
    }

    @ProcessEngineWorker(topic = "explicit")
    @Throws(FailJobException::class)
    fun explicit() {
      throw FailJobException("Explicit retry", ConnectException("Connection refused"), 4, Duration.ofSeconds(30))
    }
  }
}
