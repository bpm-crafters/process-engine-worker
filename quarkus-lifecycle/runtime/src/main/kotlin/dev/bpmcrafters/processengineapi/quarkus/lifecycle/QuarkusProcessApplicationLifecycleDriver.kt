package dev.bpmcrafters.processengineapi.quarkus.lifecycle

import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycle
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycleParticipant
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase.Companion.RUNNING
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase.Companion.STOPPED
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase.Companion.STOPPING
import dev.bpmcrafters.processengineapi.lifecycle.TaskSubscriptionRegistrationContext
import dev.bpmcrafters.processengineapi.task.TaskSubscriptionApi
import io.quarkus.arc.Arc
import io.quarkus.arc.InstanceHandle
import io.quarkus.runtime.ShutdownEvent
import io.quarkus.runtime.StartupEvent
import jakarta.annotation.Priority
import jakarta.enterprise.context.Dependent
import jakarta.enterprise.event.Event
import jakarta.enterprise.event.Observes
import jakarta.enterprise.inject.AmbiguousResolutionException
import jakarta.enterprise.inject.Any as AnyQualifier
import jakarta.enterprise.inject.Instance
import jakarta.inject.Singleton
import org.eclipse.microprofile.config.ConfigProvider
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Supplier

/** Drives the portable lifecycle for this Quarkus application context. */
@Singleton
class QuarkusProcessApplicationLifecycleDriver(
  private val lifecycle: ProcessApplicationLifecycle,
  private val events: Event<ProcessEngineApiLifecycleEvent>,
  @AnyQualifier private val participants: Instance<ProcessApplicationLifecycleParticipant>,
  @AnyQualifier private val activation: Instance<LifecycleActivation>,
  @AnyQualifier private val shutdownIntegrations: Instance<LifecycleShutdownParticipant>
) {
  private val lock = Any()
  private var startup: Startup? = null
  private var shutdown: Shutdown? = null
  private var engaged = false
  private var applicationClassLoader: ClassLoader? = null
  private var subscription: InstanceHandle<TaskSubscriptionApi>? = null
  @Volatile private var shutdownParticipants = emptyList<LifecycleShutdownParticipant>()
  private val shutdownCallback = ThreadLocal<Boolean>()

  fun onStartup(@Observes @Priority(STARTUP_PRIORITY) event: StartupEvent) = startLifecycle()

  fun onShutdown(@Observes event: ShutdownEvent) = stop(containerTeardown = true)

  /** Starts once and rejects attempts to restart this context after shutdown. */
  fun startLifecycle() {
    val (attempt, owner) = synchronized(lock) {
      check(shutdown == null) { "The process application lifecycle has already entered shutdown. Start a fresh application context." }
      startup?.let { it to false } ?: (Startup().also { startup = it } to true)
    }
    if (!owner) {
      if (attempt.result.isDone || (attempt.thread !== Thread.currentThread() && !inShutdownCallback())) {
        attempt.result.join()?.let { throw it }
      }
      return
    }
    runStartup(attempt)
  }

  private fun runStartup(attempt: Startup) {
    val startupFailure = capture(::start)?.let { if (it is LifecycleParticipantError) it.cause ?: it else it }
    val (failure, stop) = synchronized(lock) {
      val failure = startupFailure ?: shutdown?.let {
        IllegalStateException("Process application lifecycle shutdown was requested during startup")
      }
      attempt.thread = null
      if (failure != null) {
        val stop = shutdown ?: Shutdown().also { shutdown = it }
        stop.recordStartupFailure(failure)
      }
      failure to shutdown
    }
    if (stop != null) {
      val caller = stopCaller(stop)
      beginStop(stop, caller.cannotWait)
      if (!caller.cannotWait) awaitStop(stop, containerTeardown = false)
    }
    attempt.result.complete(failure)
    if (failure != null) throw failure
  }

  private fun start() {
    applicationClassLoader = Thread.currentThread().contextClassLoader
    val policies = activation.toList()
    val required = policies.filter { it.requiresLifecycle() }
    val enabled = ConfigProvider.getConfig().getOptionalValue(ENABLED, Boolean::class.javaObjectType).orElse(null)
    check(enabled != false || required.isEmpty()) { "An active CDI integration requires the process application lifecycle; $ENABLED cannot be false" }
    if (enabled == false || (enabled == null && policies.isNotEmpty() && required.isEmpty())) return
    required.forEach { it.validateRequiredClients() }
    val supplier = subscriptionSupplier() ?: return
    check(lifecycle.getPhase() < STOPPING) { "The process application lifecycle has already entered shutdown. Start a fresh application context." }
    shutdownParticipants = shutdownIntegrations.toList()
    installParticipants()
    val handle = supplier.get()
    subscription = handle
    val context = TaskSubscriptionRegistrationContext(handle.get())
    engaged = true
    lifecycle.transitionTo(RUNNING, context)
    val phase = lifecycle.getPhase()
    check(phase in RUNNING until STOPPING) { "Process application lifecycle must reach RUNNING before application readiness; current phase is $phase" }
  }

  private fun subscriptionSupplier(): Supplier<InstanceHandle<TaskSubscriptionApi>>? {
    val type = TaskSubscriptionApi::class.java
    return try {
      Arc.container().beanInstanceSupplier(type)
    } catch (failure: AmbiguousResolutionException) {
      throw IllegalStateException("Process application lifecycle requires exactly one @Default CDI bean of type ${type.name}", failure)
    }
  }

  private fun installParticipants() {
    shutdownParticipants.forEach { participant ->
      lifecycle.register(phaseParticipant(STOPPING) { collectBarrier(participant) })
    }
    events.publishers().forEach(lifecycle::register)
    participants.forEach { participant ->
      lifecycle.register(phaseParticipant(participant.getPhase(), participant::onPhase))
    }
  }

  /**
   * Closes admission, then waits for active calls and unsubscribe outside the portable monitor.
   * A delivery or shutdown callback never waits for itself. Caller-owned transactions defer STOPPED.
   */
  fun stopLifecycle() = stop(containerTeardown = false)

  private fun stop(containerTeardown: Boolean) {
    val (state, starting) = synchronized(lock) {
      (shutdown ?: Shutdown().also { shutdown = it }) to startup?.thread
    }
    if (starting === Thread.currentThread() || shutdownCallback.get() == true) return
    val caller = stopCaller(state)
    if (starting == null) beginStop(state, caller.cannotWait)
    if (caller.probeFailed) throw checkNotNull(state.failure())
    if (caller.cannotWait) return
    awaitStop(state, containerTeardown)
    state.failure()?.let { throw it }
  }

  private fun stopCaller(state: Shutdown): StopCaller {
    if (state.finished.isDone) return StopCaller(false, false)
    var callback = false
    var probeFailed = false
    shutdownParticipants.forEach { participant ->
      val failure = capture {
        if (participant.isShutdownCallback()) callback = true
      }
      if (failure != null) {
        state.recordFailure(failure)
        probeFailed = true
      }
    }
    return StopCaller(callback || probeFailed, probeFailed)
  }

  private fun collectBarrier(participant: LifecycleShutdownParticipant) {
    val state = synchronized(lock) { shutdown } ?: return
    if (!state.invoked.add(participant)) return
    state.barriers.add(participant.beginShutdown())
  }

  private fun beginStop(state: Shutdown, forceAsync: Boolean) {
    if (!state.begun.compareAndSet(false, true)) return
    inCallback {
      // An overriding coordinator might abort or not dispatch our STOPPING participants.
      if (engaged) {
        state.recordFailure(capture { lifecycle.transitionTo(STOPPING) })
        shutdownParticipants.forEach { state.recordFailure(capture { collectBarrier(it) }) }
      }
      settleBarriers(state, forceAsync)
    }
  }

  private fun settleBarriers(state: Shutdown, forceAsync: Boolean) {
    val drained = settle(state, LifecycleShutdownBarrier::drained)
    val transactions = settle(state, LifecycleShutdownBarrier::transactionsReleased)
    val finishInline = !forceAsync && drained.isDone && transactions.isDone
    drained.thenAccept { drainFailure ->
      state.transactions = transactions
      state.recordFailure(drainFailure)
      state.drained.complete(null)
      transactions.thenAccept { transactionFailure ->
        state.recordFailure(transactionFailure)
        val finish = Runnable { inCallback { finishStop(state) } }
        if (finishInline) finish.run() else offloadStop(state, finish)
      }
    }
  }

  private fun offloadStop(state: Shutdown, finish: Runnable) {
    // A STOPPED observer may close an SDK that joins its delivery executor. Do not run on
    // that delivery stack (even after decrementing its lease), on a TX callback, or on a pool
    // the application might have to drain. Only one finisher is launched per application.
    val failure = capture {
      Thread(null, finish, "process-application-lifecycle-stop", 0, false).apply {
        isDaemon = true
        contextClassLoader = applicationClassLoader
      }.start()
    }
    if (failure != null) {
      state.recordFailure(failure)
      completeStop(state)
    }
  }

  private fun finishStop(state: Shutdown) {
    state.barriers.forEach { state.recordFailure(capture(it.cleanup::run)) }
    if (engaged) state.recordFailure(capture { lifecycle.transitionTo(STOPPED) })
    state.recordFailure(capture(::destroySubscription))
    completeStop(state)
  }

  private fun completeStop(state: Shutdown) {
    val failure = state.failure()
    state.finished.complete(null)
    if (failure != null) LOGGER.log(System.Logger.Level.ERROR, "Process application lifecycle shutdown failed", failure)
  }

  private fun destroySubscription() {
    val handle = subscription
    subscription = null
    if (handle?.bean?.scope == Dependent::class.java) handle.destroy()
  }

  private fun awaitStop(state: Shutdown, containerTeardown: Boolean) {
    state.drained.join()
    // Container teardown must not dispose CDI beans before STOPPED, unless this caller
    // holds a retained transaction. Probe only now: a participant before STOPPING may
    // still have admitted work in the caller's transaction before admission closed.
    if (state.transactions.isDone || (containerTeardown && !cannotWaitForTransactions(state))) state.finished.join()
  }

  private fun cannotWaitForTransactions(state: Shutdown): Boolean {
    var cannotWait = false
    shutdownParticipants.forEach { participant ->
      val failure = capture { if (participant.ownsPendingShutdownTransaction()) cannotWait = true }
      if (failure != null) {
        state.recordFailure(failure)
        cannotWait = true
      }
    }
    return cannotWait
  }

  private fun inShutdownCallback(): Boolean =
    shutdownCallback.get() == true || shutdownParticipants.any { it.isShutdownCallback() }

  private fun inCallback(action: () -> Unit) {
    val previous = shutdownCallback.get()
    shutdownCallback.set(true)
    try {
      action()
    } finally {
      if (previous == null) shutdownCallback.remove() else shutdownCallback.set(previous)
    }
  }

  private fun settle(
    state: Shutdown,
    stage: (LifecycleShutdownBarrier) -> CompletionStage<Void>
  ): CompletableFuture<Throwable?> {
    val outcomes = state.barriers.map { stage(it).handle { _, failure -> failure }.toCompletableFuture() }
    return CompletableFuture.allOf(*outcomes.toTypedArray()).thenApply {
      outcomes.fold(null as Throwable?) { previous, outcome -> aggregate(previous, outcome.join()) }
    }
  }

  private class Startup {
    var thread: Thread? = Thread.currentThread()
    val result = CompletableFuture<Throwable?>()
  }

  private data class StopCaller(val cannotWait: Boolean, val probeFailed: Boolean)

  private class Shutdown {
    val begun = AtomicBoolean()
    val invoked = Collections.newSetFromMap(IdentityHashMap<LifecycleShutdownParticipant, Boolean>())
    val barriers = mutableListOf<LifecycleShutdownBarrier>()
    private var startupFailure: Throwable? = null
    private var failure: Throwable? = null
    lateinit var transactions: CompletableFuture<Throwable?>
    val drained = CompletableFuture<Void>()
    val finished = CompletableFuture<Void>()

    @Synchronized
    fun recordFailure(next: Throwable?) {
      if (next == null) return
      if (failure == null) startupFailure?.let { aggregate(it, next) }
      failure = aggregate(failure, next)
    }

    @Synchronized
    fun recordStartupFailure(original: Throwable) {
      startupFailure = original
      aggregate(original, failure)
    }

    @Synchronized
    fun failure(): Throwable? = failure
  }

  companion object {
    const val STARTUP_PRIORITY = 3000
    private const val ENABLED = "dev.bpm-crafters.process-api.lifecycle.enabled"
    private val LOGGER = System.getLogger(QuarkusProcessApplicationLifecycleDriver::class.java.name)

    private fun capture(action: () -> Unit): Throwable? = try {
      action()
      null
    } catch (failure: Throwable) {
      failure
    }

    private fun aggregate(first: Throwable?, next: Throwable?): Throwable? {
      if (first == null) return next
      if (next != null && next !== first) first.addSuppressed(next)
      return first
    }
  }
}
