package dev.bpmcrafters.processengine.worker.quarkus

import dev.bpmcrafters.processengine.worker.ProcessEngineWorker
import dev.bpmcrafters.processengineapi.Empty
import dev.bpmcrafters.processengineapi.MetaInfo
import dev.bpmcrafters.processengineapi.MetaInfoAware
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycle
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycleContext
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycleParticipant
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.ProcessApplicationStoppedEvent
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.TaskSubscriptionRegistrationEvent
import dev.bpmcrafters.processengineapi.task.*
import io.quarkus.test.QuarkusExtensionTest
import jakarta.annotation.PreDestroy
import jakarta.enterprise.context.Dependent
import jakarta.enterprise.event.Observes
import jakarta.inject.Inject
import jakarta.inject.Singleton
import jakarta.transaction.Status
import jakarta.transaction.TransactionManager
import jakarta.transaction.Transactional
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

class LifecycleCoordinationTest {
  companion object {
    @JvmField
    @RegisterExtension
    val APP = QuarkusExtensionTest().withApplicationRoot {
      it.addClasses(
        State::class.java, Engine::class.java,
        Workers::class.java, Handle::class.java, Metadata::class.java
      )
    }
  }

  @Inject
  lateinit var state: State
  @Inject
  lateinit var transactions: TransactionManager

  @Test
  fun shutdownInsideDeliveryCancelsUncommittedCallbacksAndDisposesOnlyAfterAsyncUnsubscribe() {
    val executor = Executors.newSingleThreadExecutor()
    transactions.setTransactionTimeout(15)
    transactions.begin()
    try {
      val ambient = transactions.transaction
      state.deliver("ambient", "ambient-task")
      assertThat(state.failed).isEmpty()
      assertThat(state.completed).isEmpty()
      state.deliver("stop", "stop-task")
      assertThat(state.failed).isEmpty()
      state.stopReturned.get(5, TimeUnit.SECONDS)
      assertThat(transactions.transaction).isSameAs(ambient)
      assertThat(ambient.status).isEqualTo(Status.STATUS_ACTIVE)
      assertThat(state.completed).containsExactly("stop-task")
      assertThat(state.disposed).hasValue(0)
      state.allUnsubscribed.get(5, TimeUnit.SECONDS)
      assertThat(state.unsubscribes).hasValue(2)
      state.unsubscribeResult.complete(Empty)
      assertThat(state.disposed).hasValue(0)
      assertThat(state.stopped).isNotDone()
      // An external caller waits for drain/unsubscribe, but cannot wait for its own ambient transaction.
      state.runtime.shutdownWorkers()
      assertThat(state.stopped).isNotDone()
      val teardownEntered = CompletableFuture<Void>()
      val teardown = executor.submit {
        teardownEntered.complete(null)
        state.runtime.shutdownWorkers()
        state.lifecycle.transitionTo(ProcessApplicationPhase.STOPPED)
      }
      teardownEntered.get(5, TimeUnit.SECONDS)
      assertThatThrownBy { teardown.get(150, TimeUnit.MILLISECONDS) }.isInstanceOf(TimeoutException::class.java)
      transactions.commit()
      teardown.get(5, TimeUnit.SECONDS)
      state.stopped.get(5, TimeUnit.SECONDS)
      state.allDisposed.get(5, TimeUnit.SECONDS)
      assertThat(state.disposed).hasValue(1)
      assertThat(state.closed).hasValue(0)
      assertThat(state.completed).containsExactly("stop-task")
      assertThat(state.failed).isEmpty()
      assertThat(state.events.indexOf("complete:stop-task")).isLessThan(state.events.indexOf("dispose"))
    } finally {
      state.unsubscribeResult.complete(Empty)
      if (transactions.transaction != null) transactions.rollback()
      transactions.setTransactionTimeout(0)
      executor.shutdownNow()
    }
  }

  class Handle : TaskSubscription
  class Metadata : MetaInfo

  @Singleton
  class State {
    val commands = ConcurrentHashMap<String, SubscribeForTaskCmd>()
    val events = CopyOnWriteArrayList<String>()
    val completed = CopyOnWriteArrayList<String>()
    val failed = CopyOnWriteArrayList<String>()
    val disposed = AtomicInteger()
    val closed = AtomicInteger()
    val unsubscribes = AtomicInteger()
    val allUnsubscribed = CompletableFuture<Void>()
    val unsubscribeResult = CompletableFuture<Empty>()
    val stopReturned = CompletableFuture<Void>()
    val stopped = CompletableFuture<Void>()
    val allDisposed = CompletableFuture<Void>()
    @Inject lateinit var runtime: WorkerRuntime
    @Inject lateinit var lifecycle: ProcessApplicationLifecycle
    lateinit var registrationClient: TaskSubscriptionApi

    fun duringRegistration(@Observes event: TaskSubscriptionRegistrationEvent) {
      registrationClient = event.context.getTaskSubscriptionApi()
    }

    fun afterStop(@Observes event: ProcessApplicationStoppedEvent) {
      stopped.complete(null)
    }

    fun deliver(topic: String, id: String) {
      commands[topic]!!.action.accept(TaskInformation(id, mapOf("processInstanceId" to "process")), emptyMap())
    }
  }

  @Singleton
  class Workers {
    @Inject
    lateinit var state: State

    @Transactional
    @ProcessEngineWorker(topic = "ambient")
    fun ambient(): Map<String, Any?> = mapOf("value" to "ambient")

    @Transactional(Transactional.TxType.REQUIRES_NEW)
    @ProcessEngineWorker(topic = "stop", completion = ProcessEngineWorker.Completion.BEFORE_COMMIT)
    fun stop(): Map<String, Any?> {
      state.runtime.shutdownWorkers()
      state.stopReturned.complete(null)
      return mapOf("value" to "stop")
    }
  }

  @Dependent
  class Engine : TaskSubscriptionApi, ServiceTaskCompletionApi, AutoCloseable {
    @Inject
    lateinit var state: State
    override fun subscribeForTask(command: SubscribeForTaskCmd): CompletableFuture<TaskSubscription> {
      state.commands[requireNotNull(command.taskDescriptionKey)] = command
      return CompletableFuture.completedFuture(Handle())
    }

    override fun unsubscribe(command: UnsubscribeFromTaskCmd): CompletableFuture<Empty> {
      assertThat(state.registrationClient).isSameAs(this)
      if (state.unsubscribes.incrementAndGet() == 2) state.allUnsubscribed.complete(null)
      return state.unsubscribeResult
    }

    override fun getSupportedRestrictions(): Set<String> = emptySet()
    override fun meta(instance: MetaInfoAware): MetaInfo = Metadata()
    override fun completeTask(command: CompleteTaskCmd): CompletableFuture<Empty> {
      state.completed.add(command.taskId)
      state.events.add("complete:${command.taskId}")
      return CompletableFuture.completedFuture(Empty)
    }

    override fun completeTaskByError(command: CompleteTaskByErrorCmd): CompletableFuture<Empty> = throw AssertionError("Unexpected business error")
    override fun failTask(command: FailTaskCmd): CompletableFuture<Empty> {
      state.failed.add(command.taskId)
      return CompletableFuture.completedFuture(Empty)
    }

    @PreDestroy
    fun dispose() {
      state.events.add("dispose")
      state.runtime.shutdownWorkers()
      if (state.disposed.incrementAndGet() == 1) state.allDisposed.complete(null)
    }

    override fun close() {
      state.closed.incrementAndGet()
    }
  }
}

class LateTeardownTransactionTest {
  companion object {
    @JvmField @RegisterExtension
    val APP = QuarkusExtensionTest().withApplicationRoot {
      it.addClasses(
        LifecycleCoordinationTest.State::class.java, LifecycleCoordinationTest.Engine::class.java,
        LifecycleCoordinationTest.Workers::class.java, LifecycleCoordinationTest.Handle::class.java,
        LifecycleCoordinationTest.Metadata::class.java, DeliverWhileEnteringShutdown::class.java
      )
    }
  }

  @Inject lateinit var state: LifecycleCoordinationTest.State
  @Inject lateinit var transactions: TransactionManager

  @Test
  fun rechecksTransactionOwnershipAfterPortableTransitionAdmitsALateDelivery() {
    val executor = Executors.newSingleThreadExecutor()
    try {
      val teardown = executor.submit {
        transactions.setTransactionTimeout(8)
        transactions.begin()
        try {
          state.unsubscribeResult.complete(Empty)
          state.lifecycle.transitionTo(ProcessApplicationPhase.STOPPED)
          state.runtime.shutdownWorkers()
          assertThat(state.events).contains("late delivery returned")
          assertThat(state.stopped).isCompleted()
          assertThat(state.disposed).hasValue(0)
          transactions.commit()
        } finally {
          if (transactions.transaction != null) transactions.rollback()
          transactions.setTransactionTimeout(0)
        }
      }
      teardown.get(5, TimeUnit.SECONDS)
      state.stopped.get(5, TimeUnit.SECONDS)
      state.allDisposed.get(5, TimeUnit.SECONDS)
      assertThat(state.unsubscribes).hasValue(2)
      assertThat(state.disposed).hasValue(1)
      assertThat(state.completed).isEmpty()
      assertThat(state.failed).isEmpty()
    } finally {
      executor.shutdownNow()
    }
  }

  @Singleton
  class DeliverWhileEnteringShutdown : ProcessApplicationLifecycleParticipant {
    @Inject lateinit var state: LifecycleCoordinationTest.State

    override fun getPhase(): Int = ProcessApplicationPhase.RUNNING + 1

    override fun onPhase(context: ProcessApplicationLifecycleContext) {
      state.deliver("ambient", "late-transaction")
      state.events.add("late delivery returned")
    }
  }
}
