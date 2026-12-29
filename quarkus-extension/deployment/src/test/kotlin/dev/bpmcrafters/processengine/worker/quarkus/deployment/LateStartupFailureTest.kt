package dev.bpmcrafters.processengine.worker.quarkus.deployment

import dev.bpmcrafters.processengineapi.Empty
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycle
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.ProcessApplicationStoppedEvent
import dev.bpmcrafters.processengineapi.task.UnsubscribeFromTaskCmd
import io.quarkus.runtime.StartupEvent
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
import java.util.concurrent.atomic.AtomicBoolean

class LateStartupFailureTest {
  companion object {
    private const val STOPPED_AFTER_DRAIN = "worker-test.late-startup.stopped-after-drain"

    @JvmField @RegisterExtension
    val APP = QuarkusExtensionTest()
      .setBeforeAllCustomizer { System.clearProperty(STOPPED_AFTER_DRAIN) }
      .withApplicationRoot {
        it.addClasses(
          DisabledWorkerTest.UnusedWorker::class.java, Engine::class.java, WorkerExtensionTest.Engine::class.java,
          WorkerExtensionTest.TestSubscription::class.java
        )
      }.assertException {
        assertThat(it).hasStackTraceContaining("late startup observer failed")
        assertThat(System.getProperty(STOPPED_AFTER_DRAIN)).isEqualTo("true")
      }.setAfterAllCustomizer { System.clearProperty(STOPPED_AFTER_DRAIN) }
  }

  @Test
  fun drainsWorkersBeforeBridgeStopsDuringCdiTeardown() = Unit

  @Singleton
  @Alternative
  @Priority(1)
  class Engine : WorkerExtensionTest.Engine() {
    @Inject lateinit var lifecycle: ProcessApplicationLifecycle
    private val unsubscribed = AtomicBoolean()

    fun failAfterBridgeStartup(@Observes @Priority(Int.MAX_VALUE) event: StartupEvent) {
      assertThat(lifecycle.getPhase()).isEqualTo(ProcessApplicationPhase.RUNNING)
      assertThat(subscriptions).hasSize(1)
      error("late startup observer failed")
    }

    override fun unsubscribe(command: UnsubscribeFromTaskCmd): CompletableFuture<Empty> =
      CompletableFuture.supplyAsync {
        // This would be blocked until after STOPPED if portable dispatch initiated the drain.
        lifecycle.transitionTo(ProcessApplicationPhase.RUNNING)
        unsubscribed.set(true)
        Empty
      }.orTimeout(5, TimeUnit.SECONDS)

    fun stopped(@Observes event: ProcessApplicationStoppedEvent) {
      System.setProperty(STOPPED_AFTER_DRAIN, unsubscribed.get().toString())
    }
  }
}
