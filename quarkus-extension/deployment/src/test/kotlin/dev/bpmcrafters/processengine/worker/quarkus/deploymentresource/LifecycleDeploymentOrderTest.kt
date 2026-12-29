package dev.bpmcrafters.processengine.worker.quarkus.deploymentresource

import dev.bpmcrafters.processengine.worker.ProcessEngineWorker
import dev.bpmcrafters.processengine.worker.quarkus.WorkerRuntime
import dev.bpmcrafters.processengine.worker.quarkus.deployment.WorkerExtensionTest
import dev.bpmcrafters.processengineapi.deploy.DeploymentInformation
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.ProcessApplicationRunningEvent
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.ProcessApplicationStoppedEvent
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycle
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase
import dev.bpmcrafters.processengineapi.task.SubscribeForTaskCmd
import dev.bpmcrafters.processengineapi.task.TaskSubscription
import dev.bpmcrafters.processengineapi.task.TaskInformation
import io.quarkus.arc.Arc
import io.quarkus.test.QuarkusExtensionTest
import jakarta.annotation.Priority
import jakarta.enterprise.event.Observes
import jakarta.enterprise.inject.Alternative
import jakarta.inject.Inject
import jakarta.inject.Singleton
import jakarta.transaction.TransactionManager
import jakarta.transaction.Transactional
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class LifecycleDeploymentOrderTest {
  companion object {
    @JvmField @RegisterExtension
    val APP = QuarkusExtensionTest().withApplicationRoot {
      it.addClasses(
        Worker::class.java, Engine::class.java, RecordingDeployment::class.java,
        WorkerExtensionTest.Engine::class.java, WorkerExtensionTest.TestSubscription::class.java
      )
    }.overrideRuntimeConfigKey("dev.bpm-crafters.process-api.worker.deployment.enabled", "true")
      .overrideRuntimeConfigKey("quarkus.thread-pool.core-threads", "1")
      .overrideRuntimeConfigKey("quarkus.thread-pool.max-threads", "1")
  }

  @Inject lateinit var deployment: RecordingDeployment
  @Inject lateinit var runtime: WorkerRuntime
  @Inject lateinit var lifecycle: ProcessApplicationLifecycle
  @Inject lateinit var engine: Engine
  @Inject lateinit var transactions: TransactionManager

  @Test
  fun soleArcThreadDrainsItsOwnAlreadyCommittedWorkerCompletion() {
    assertThat(deployment.calls).containsExactly("deploy", "subscribe", "running")
    val stopped = Arc.container().executorService.submit {
      transactions.begin()
      try {
        val subscription = engine.subscriptions.values.single()
        subscription.action.accept(TaskInformation("committed", mapOf("processInstanceId" to "order")), emptyMap())
        transactions.commit()
      } finally {
        if (transactions.transaction != null) transactions.rollback()
      }
      // After-commit was admitted but its managed task cannot start until this sole thread returns.
      assertThat(engine.completionCounts).isEmpty()
      runtime.shutdownWorkers()
      lifecycle.transitionTo(ProcessApplicationPhase.STOPPED)
    }
    stopped.get(5, TimeUnit.SECONDS)
    assertThat(engine.completionCounts).containsOnlyKeys("committed").containsEntry("committed", 1)
    assertThat(deployment.calls).containsExactly("deploy", "subscribe", "running", "stopped")
  }

  @Singleton
  class RecordingDeployment : ProcessDeployment {
    val calls = ArrayList<String>()

    override fun deployResources(): DeploymentInformation? {
      calls.add("deploy")
      return null
    }

    fun activate(@Observes event: ProcessApplicationRunningEvent) {
      calls.add("running")
    }

    fun stop(@Observes event: ProcessApplicationStoppedEvent) {
      calls.add("stopped")
    }
  }

  @Singleton
  @Alternative
  @Priority(1)
  class Engine : WorkerExtensionTest.Engine() {
    @Inject lateinit var deployment: RecordingDeployment

    override fun subscribeForTask(command: SubscribeForTaskCmd): CompletableFuture<TaskSubscription> {
      deployment.calls.add("subscribe")
      return super.subscribeForTask(command)
    }
  }

  @Singleton
  class Worker {
    @Transactional
    @ProcessEngineWorker
    fun work() = Unit
  }
}
