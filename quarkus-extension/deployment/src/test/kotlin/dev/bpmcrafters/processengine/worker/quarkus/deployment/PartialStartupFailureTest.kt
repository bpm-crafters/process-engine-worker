package dev.bpmcrafters.processengine.worker.quarkus.deployment

import dev.bpmcrafters.processengine.worker.ProcessEngineWorker
import dev.bpmcrafters.processengineapi.Empty
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycle
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.ProcessApplicationStoppingEvent
import dev.bpmcrafters.processengineapi.task.SubscribeForTaskCmd
import dev.bpmcrafters.processengineapi.task.TaskSubscription
import dev.bpmcrafters.processengineapi.task.UnsubscribeFromTaskCmd
import io.quarkus.test.QuarkusExtensionTest
import jakarta.annotation.PreDestroy
import jakarta.annotation.Priority
import jakarta.enterprise.context.Dependent
import jakarta.enterprise.event.Observes
import jakarta.enterprise.inject.Alternative
import jakarta.inject.Inject
import jakarta.inject.Singleton
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class PartialStartupFailureTest {
  companion object {
    private const val UNSUBSCRIBED = "worker-test.partial.unsubscribed"
    private const val DESTROYED = "worker-test.partial.destroyed"

    @JvmField
    @RegisterExtension
    val APP = QuarkusExtensionTest().setBeforeAllCustomizer {
      System.setProperty(UNSUBSCRIBED, "0")
      System.setProperty(DESTROYED, "0")
    }.withApplicationRoot {
      it.addClasses(TwoWorkers::class.java, FailingEngine::class.java, WorkerExtensionTest.Engine::class.java, Handle::class.java)
    }
      .assertException {
        assertThat(it).hasStackTraceContaining("subscription failed")
        assertThat(it).hasStackTraceContaining("cleanup unsubscribe failed")
        assertThat(it).hasStackTraceContaining("fatal stopping observer")
        assertThat(System.getProperty(UNSUBSCRIBED)).isEqualTo("1")
        assertThat(System.getProperty(DESTROYED)).isEqualTo("2")
      }.setAfterAllCustomizer {
        System.clearProperty(UNSUBSCRIBED)
        System.clearProperty(DESTROYED)
      }
  }

  @Test
  fun unsubscribesEarlierHandleAndReleasesOwnedDependentClients() {
  }

  @Singleton
  class TwoWorkers {
    fun failStopping(@Observes event: ProcessApplicationStoppingEvent) {
      throw AssertionError("fatal stopping observer")
    }

    @ProcessEngineWorker
    fun first() {
    }

    @ProcessEngineWorker
    fun second() {
    }
  }

  @Dependent
  @Alternative
  @Priority(1)
  class FailingEngine : WorkerExtensionTest.Engine() {
    @Inject lateinit var lifecycle: ProcessApplicationLifecycle
    private var subscriptionCount = 0
    private val acquired = Handle()

    override fun subscribeForTask(command: SubscribeForTaskCmd): CompletableFuture<TaskSubscription> {
      if (++subscriptionCount == 2) return CompletableFuture.failedFuture(IllegalStateException("subscription failed"))
      return CompletableFuture.completedFuture(acquired)
    }

    override fun unsubscribe(command: UnsubscribeFromTaskCmd): CompletableFuture<Empty> {
      assertThat(command.subscription).isSameAs(acquired)
      return CompletableFuture.supplyAsync<Empty> {
        // This call needs the coordinator monitor, even though rollback already requested STOPPED.
        lifecycle.transitionTo(ProcessApplicationPhase.STOPPING)
        System.setProperty(UNSUBSCRIBED, (System.getProperty(UNSUBSCRIBED).toInt() + 1).toString())
        throw IllegalStateException("cleanup unsubscribe failed")
      }.orTimeout(5, TimeUnit.SECONDS)
    }

    @PreDestroy
    fun destroyed() {
      assertThat(System.getProperty(UNSUBSCRIBED)).isEqualTo("1")
      System.setProperty(DESTROYED, (System.getProperty(DESTROYED).toInt() + 1).toString())
    }
  }

  class Handle : TaskSubscription
}
