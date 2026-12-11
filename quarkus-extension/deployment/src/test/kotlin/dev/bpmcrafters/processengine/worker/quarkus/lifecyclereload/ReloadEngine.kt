package dev.bpmcrafters.processengine.worker.quarkus.lifecyclereload

import dev.bpmcrafters.processengine.worker.ProcessEngineWorker
import dev.bpmcrafters.processengineapi.CommonRestrictions
import dev.bpmcrafters.processengineapi.Empty
import dev.bpmcrafters.processengineapi.MetaInfo
import dev.bpmcrafters.processengineapi.MetaInfoAware
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycle
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.ProcessEngineApiLifecycleEvent
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.QuarkusProcessApplicationLifecycleDriver.Companion.STARTUP_PRIORITY
import dev.bpmcrafters.processengineapi.task.*
import io.quarkus.runtime.StartupEvent
import jakarta.annotation.PreDestroy
import jakarta.annotation.Priority
import jakarta.enterprise.event.Observes
import jakarta.inject.Inject
import jakarta.inject.Singleton
import jakarta.transaction.Status
import jakarta.transaction.TransactionManager
import jakarta.transaction.Transactional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@Singleton
class ReloadEngine @Inject constructor(
  private val lifecycle: ProcessApplicationLifecycle,
  private val transactions: TransactionManager
) :
  TaskSubscriptionApi, ServiceTaskCompletionApi {
  private var generation = 0
  private val subscription = AtomicReference<Subscription>()

  fun beforeBridge(@Observes @Priority(STARTUP_PRIORITY - 1) event: StartupEvent) {
    check(generation == 0) { "Dev-mode generations must not share engine fixtures" }
    generation = ReloadTrace.startGeneration(lifecycle.getPhase())
  }

  fun phase(@Observes @Priority(2000) event: ProcessEngineApiLifecycleEvent) {
    val phase = event.getPhase()
    if (phase == ProcessApplicationPhase.STOPPED) check(subscription.get() == null)
    record("phase:$phase")
  }

  fun deliverAfterBridge(@Observes @Priority(STARTUP_PRIORITY + 1) event: StartupEvent) {
    record("ready:${lifecycle.getPhase()}")
    deliver("reload-$generation")
    if (generation == 1) {
      Thread(::holdBorrowedDelivery, "lifecycle-reload-transaction-owner").apply { isDaemon = true }.start()
    }
  }

  private fun deliver(id: String) {
    val command = checkNotNull(subscription.get()) { "No worker subscription at startup" }.command
    val task = TaskInformation(id, mapOf(CommonRestrictions.PROCESS_INSTANCE_ID to "dev-mode"))
    command.action.accept(task, emptyMap())
  }

  private fun holdBorrowedDelivery() {
    try {
      transactions.begin()
      val owned = checkNotNull(transactions.transaction)
      deliver("borrowed")
      check(transactions.transaction === owned && transactions.status == Status.STATUS_ACTIVE)
      record("owner-accepted")
      ReloadTrace.await(ReloadTrace.ALLOW_COMMIT, 35)
      record("owner-committing")
      transactions.commit()
      record("owner-committed")
    } catch (failure: Exception) {
      record("owner-failed:$failure")
      throw failure
    } finally {
      try {
        if (transactions.transaction != null) transactions.rollback()
      } finally {
        record("owner-finished")
      }
    }
  }

  @PreDestroy
  fun disposeClient() { record("client-disposed") }

  override fun subscribeForTask(command: SubscribeForTaskCmd): CompletableFuture<TaskSubscription> {
    check(command.taskDescriptionKey == "reload-worker")
    val handle = Subscription(command)
    check(subscription.compareAndSet(null, handle)) { "Worker subscribed twice in generation $generation" }
    record("subscribe")
    return CompletableFuture.completedFuture(handle)
  }

  override fun unsubscribe(command: UnsubscribeFromTaskCmd): CompletableFuture<Empty> {
    val handle = command.subscription as? Subscription
    if (handle == null || !subscription.compareAndSet(handle, null)) {
      record("invalid-unsubscribe")
      return CompletableFuture.failedFuture(IllegalStateException("Expected the active subscription for generation $generation"))
    }
    record("unsubscribe")
    return CompletableFuture.completedFuture(Empty)
  }

  override fun completeTask(command: CompleteTaskCmd): CompletableFuture<Empty> {
    record("complete:${command.taskId}:${command.get()["value"]}")
    return CompletableFuture.completedFuture(Empty)
  }

  override fun completeTaskByError(command: CompleteTaskByErrorCmd): CompletableFuture<Empty> =
    unexpected("business error", command.taskId)

  override fun failTask(command: FailTaskCmd): CompletableFuture<Empty> = unexpected("failure", command.taskId)

  private fun unexpected(outcome: String, taskId: String): CompletableFuture<Empty> {
    record("unexpected:$outcome:$taskId")
    return CompletableFuture.failedFuture(IllegalStateException("Unexpected $outcome for $taskId"))
  }

  override fun getSupportedRestrictions(): Set<String> = emptySet()
  override fun meta(caller: MetaInfoAware): MetaInfo = Metadata()

  private fun record(event: String) = ReloadTrace.record("$generation:$event")

  class Subscription(val command: SubscribeForTaskCmd) : TaskSubscription
  class Metadata : MetaInfo
}

@Singleton
class ReloadWorker @Inject constructor(private val transactions: TransactionManager) {
  @Transactional
  @ProcessEngineWorker(topic = "reload-worker", completion = ProcessEngineWorker.Completion.AFTER_COMMIT)
  fun handle(task: TaskInformation): Map<String, Any?> {
    if (task.taskId == "borrowed") {
      check(transactions.status == Status.STATUS_ACTIVE)
      ReloadTrace.record("1:borrowed-invoked")
    }
    return mapOf("value" to "handled")
  }
}

/** Use strings to share assertions across dev-mode classloaders without retaining runtime objects. */
object ReloadTrace {
  private const val PROPERTY = "process-engine-worker.test.lifecycle-reload.trace"
  const val ALLOW_COMMIT = "test:allow-commit"
  // An interned string gives both classloaders a monitor without sharing application objects.
  @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
  private val gate = PROPERTY.intern() as java.lang.Object

  fun startGeneration(phase: Int): Int = synchronized(gate) {
    val generation = events().count { ":before:" in it } + 1
    record("$generation:before:$phase")
    generation
  }

  fun record(event: String) {
    synchronized(gate) {
      val previous = System.getProperty(PROPERTY, "")
      System.setProperty(PROPERTY, if (previous.isEmpty()) event else "$previous\n$event")
      gate.notifyAll()
    }
  }

  fun await(event: String, seconds: Long) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
    synchronized(gate) {
      while (event !in events()) {
        val remaining = deadline - System.nanoTime()
        check(remaining > 0) { "Timed out waiting for $event; observed ${events()}" }
        TimeUnit.NANOSECONDS.timedWait(gate, remaining)
      }
    }
  }

  fun events() = System.getProperty(PROPERTY, "").lineSequence().filter(String::isNotEmpty).toList()
  fun clear() { System.clearProperty(PROPERTY) }
}
