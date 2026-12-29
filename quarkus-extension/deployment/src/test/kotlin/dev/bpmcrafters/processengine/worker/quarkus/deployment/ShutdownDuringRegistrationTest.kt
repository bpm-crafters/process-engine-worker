package dev.bpmcrafters.processengine.worker.quarkus.deployment

import dev.bpmcrafters.processengine.worker.ProcessEngineWorker
import dev.bpmcrafters.processengine.worker.quarkus.WorkerRuntime
import dev.bpmcrafters.processengineapi.Empty
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycle
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.ProcessApplicationStoppedEvent
import dev.bpmcrafters.processengineapi.task.SubscribeForTaskCmd
import dev.bpmcrafters.processengineapi.task.TaskSubscription
import dev.bpmcrafters.processengineapi.task.UnsubscribeFromTaskCmd
import io.quarkus.test.QuarkusExtensionTest
import jakarta.annotation.Priority
import jakarta.enterprise.event.Observes
import jakarta.enterprise.inject.Alternative
import jakarta.inject.Inject
import jakarta.inject.Singleton
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class ShutdownDuringRegistrationTest {
  companion object {
    private const val SUBSCRIBE_ATTEMPTS = "worker-test.registration-shutdown.subscribe-attempts"
    private const val UNSUBSCRIBE_ATTEMPTS = "worker-test.registration-shutdown.unsubscribe-attempts"
    private const val COORDINATOR_REENTERED = "worker-test.registration-shutdown.coordinator-reentered"

    @JvmField @RegisterExtension
    val APP = QuarkusExtensionTest()
      .setBeforeAllCustomizer(::clearTrace)
      .withApplicationRoot {
        it.addClasses(
          Workers::class.java, Engine::class.java, WorkerExtensionTest.Engine::class.java,
          WorkerExtensionTest.TestSubscription::class.java
        )
      }.assertException {
        assertThat(it.stackTraceToString()).doesNotContain(TimeoutException::class.java.name)
        assertThat(it).hasStackTraceContaining("shutdown was requested during worker registration")
        assertThat(System.getProperty(SUBSCRIBE_ATTEMPTS)).isEqualTo("1")
        assertThat(System.getProperty(UNSUBSCRIBE_ATTEMPTS)).isEqualTo("1")
        assertThat(System.getProperty(COORDINATOR_REENTERED)).isEqualTo("true")
      }.setAfterAllCustomizer(::clearTrace)

    private fun clearTrace() {
      listOf(SUBSCRIBE_ATTEMPTS, UNSUBSCRIBE_ATTEMPTS, COORDINATOR_REENTERED).forEach(System::clearProperty)
    }
  }

  @Test
  fun abortsRegistrationWithoutWaitingForUnsubscribeToReenterLifecycle() = Unit

  @Singleton
  class Workers {
    @ProcessEngineWorker
    fun first() = Unit

    @ProcessEngineWorker
    fun second() = Unit
  }

  @Singleton
  @Alternative
  @Priority(1)
  class Engine : WorkerExtensionTest.Engine() {
    @Inject lateinit var runtime: WorkerRuntime
    @Inject lateinit var lifecycle: ProcessApplicationLifecycle
    private val acquired = WorkerExtensionTest.TestSubscription()
    private val rollbackStopped = CompletableFuture<Void>()
    private var subscribeAttempts = 0
    private var unsubscribeAttempts = 0

    override fun subscribeForTask(command: SubscribeForTaskCmd): CompletableFuture<TaskSubscription> {
      System.setProperty(SUBSCRIBE_ATTEMPTS, (++subscribeAttempts).toString())
      runtime.shutdownWorkers()
      return CompletableFuture.completedFuture(acquired)
    }

    override fun unsubscribe(command: UnsubscribeFromTaskCmd): CompletableFuture<Empty> {
      assertThat(command.subscription).isSameAs(acquired)
      System.setProperty(UNSUBSCRIBE_ATTEMPTS, (++unsubscribeAttempts).toString())
      // Let bridge rollback reach STOPPED before the async adapter callback takes the coordinator monitor.
      return rollbackStopped.thenApplyAsync {
        lifecycle.transitionTo(ProcessApplicationPhase.STOPPING)
        System.setProperty(COORDINATOR_REENTERED, "true")
        Empty
      }.orTimeout(5, TimeUnit.SECONDS)
    }

    fun stopped(@Observes event: ProcessApplicationStoppedEvent) {
      rollbackStopped.complete(null)
    }
  }
}
