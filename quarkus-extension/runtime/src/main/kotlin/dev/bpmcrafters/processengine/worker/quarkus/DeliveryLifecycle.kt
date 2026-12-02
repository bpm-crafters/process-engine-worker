package dev.bpmcrafters.processengine.worker.quarkus

import io.quarkus.arc.Arc
import io.quarkus.runtime.BlockingOperationControl
import jakarta.transaction.Transaction
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Executor
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Consumer

/** Drains running work, but cancels uncommitted callbacks rather than waiting for caller-owned commits. */
// Shutdown dispatchers must enqueue asynchronously or reject: closeAsync may run under the portable monitor.
class DeliveryLifecycle internal constructor(
  private val executor: Executor,
  private val contextual: Consumer<Runnable>,
  private val shutdownDispatcher: Executor,
  private val shutdownFallback: Executor
) {
  constructor(executor: Executor, contextual: Consumer<Runnable>) :
    this(executor, contextual, shutdownDispatcher(), fallbackDispatcher())

  constructor(executor: Executor) : this(executor, Consumer(::requestScoped))

  private val pending = HashSet<Ticket>()
  private val queued = LinkedHashSet<CommittedDispatch>()
  private val drained = CompletableFuture<Void>()
  private val resourcesReleased = CompletableFuture<Void>()
  private val depth = ThreadLocal<Int>()
  private var active = 0
  private var closed = false
  private var launchingDrain = false
  private var drainLaunchFailure: Throwable? = null

  fun deliver(action: Runnable) {
    check(BlockingOperationControl.isBlockingAllowed()) {
      "Process engine task delivery requires a blocking-capable thread, not an event-loop thread"
    }
    synchronized(this) {
      check(!closed) { "Worker runtime is closed" }
      active++
    }
    run(action)
  }

  /** Adapter notifications may finish accepted work, but must never revive a drained runtime. */
  fun terminate(action: Runnable) {
    synchronized(this) {
      // Once closed and idle, no admission path can acquire a new lease.
      if (closed && active == 0) return
      check(BlockingOperationControl.isBlockingAllowed()) {
        "Process engine task delivery requires a blocking-capable thread, not an event-loop thread"
      }
      active++
    }
    run(action)
  }

  private fun run(action: Runnable) {
    depth.set(currentDepth() + 1)
    try {
      contextual.accept(action)
    } finally {
      val remaining = currentDepth() - 1
      if (remaining == 0) depth.remove() else depth.set(remaining)
      synchronized(this) { active-- }
      finishDrain()
    }
  }

  fun defer(): Ticket = defer(null)

  internal fun defer(owner: Transaction?): Ticket = synchronized(this) {
    Ticket().also {
      it.owner = owner
      it.cancelled = closed
      pending.add(it)
    }
  }

  internal fun retains(owner: Transaction): Boolean = synchronized(this) {
    pending.any { it.owner === owner }
  }

  fun closeAsync(): CompletableFuture<Void> {
    val committed = synchronized(this) {
      if (closed) return drained
      closed = true
      pending.forEach { it.cancelled = true }
      queued.toList().also { launchingDrain = it.isNotEmpty() }
    }
    if (committed.isNotEmpty()) drainQueued(committed)
    finishDrain()
    return drained
  }

  private fun drainQueued(committed: List<CommittedDispatch>) {
    // The stop caller can occupy the managed executor. This thread must also be
    // independent of unsubscribe, which can itself wait for a task to complete.
    val drain = Runnable {
      committed.forEach { job ->
        try {
          job.runIfQueued()
        } catch (failure: Throwable) {
          System.getLogger(DeliveryLifecycle::class.java.name)
            .log(System.Logger.Level.ERROR, "Committed worker callback failed during shutdown", failure)
        }
      }
    }
    val failure = launchDrain(drain)
    synchronized(this) {
      drainLaunchFailure = failure
      launchingDrain = false
    }
  }

  private fun launchDrain(drain: Runnable): Throwable? {
    try {
      shutdownDispatcher.execute(drain)
      return null
    } catch (failure: Throwable) {
      try {
        shutdownFallback.execute(drain)
      } catch (fallbackFailure: Throwable) {
        if (fallbackFailure !== failure) failure.addSuppressed(fallbackFailure)
      }
      // Managed submissions remain claimable even if neither rescue dispatcher could launch.
      return failure
    }
  }

  fun inDelivery(): Boolean = currentDepth() != 0

  /** Retains dependent references until synchronizations finish, without delaying shutdown. */
  fun resourcesReleased(): CompletableFuture<Void> = resourcesReleased

  private fun currentDepth(): Int = depth.get() ?: 0

  private fun finishDrain() {
    val (release, failure) = synchronized(this) {
      // Publish any launch error before waking drain waiters, even if active jobs
      // happened to finish while dispatch was being attempted.
      if (!closed || active != 0 || launchingDrain) return
      pending.isEmpty() to drainLaunchFailure
    }
    // If no transaction remains, publish that fact before waking external shutdown callers.
    if (release) resourcesReleased.complete(null)
    if (failure == null) drained.complete(null) else drained.completeExceptionally(failure)
  }

  inner class Ticket {
    internal var owner: Transaction? = null
    var cancelled = false

    fun cancel() {
      synchronized(this@DeliveryLifecycle) { cancelled = true }
    }

    fun discard() {
      synchronized(this@DeliveryLifecycle) { pending.remove(this) }
      finishDrain()
    }

    fun dispatch(action: Runnable, asynchronous: Boolean) {
      dispatch(action, asynchronous) { throw CompletionException(it) }
    }

    fun dispatch(action: Runnable, asynchronous: Boolean, rejectedAction: Consumer<Throwable>) {
      val inline = !asynchronous && BlockingOperationControl.isBlockingAllowed()
      val committed = synchronized(this@DeliveryLifecycle) {
        if (!pending.remove(this) || closed || cancelled) null else {
          active++
          // Admission and publication are atomic with respect to closeAsync.
          CommittedDispatch(action, rejectedAction).also { if (!inline) queued.add(it) }
        }
      }
      when {
        committed == null -> finishDrain()
        inline -> run(action)
        else -> committed.submit()
      }
    }
  }

  private inner class CommittedDispatch(private val action: Runnable, private val rejectedAction: Consumer<Throwable>) {
    private var submissionFailure: Throwable? = null

    fun runIfQueued(onClaim: () -> Unit = {}) {
      val rejected = synchronized(this@DeliveryLifecycle) {
        if (!queued.remove(this)) return
        submissionFailure
      }
      onClaim()
      if (rejected == null) run(action) else run(Runnable { rejectedAction.accept(rejected) })
    }

    fun submit() {
      val started = AtomicBoolean()
      try {
        executor.execute { runIfQueued { started.set(true) } }
      } catch (rejected: RuntimeException) {
        if (started.get()) throw rejected
        synchronized(this@DeliveryLifecycle) {
          if (this !in queued) return
          submissionFailure = rejected
        }
        // Keep the rejection callback claimable by shutdown as well as the normal fallback.
        ForkJoinPool.commonPool().execute { runIfQueued() }
      }
    }
  }

  companion object {
    private fun shutdownDispatcher(): Executor {
      val applicationClassLoader = Thread.currentThread().contextClassLoader
      return Executor { drain ->
        Thread(null, drain, "process-engine-worker-committed-drain", 0, false).apply {
          isDaemon = true
          contextClassLoader = applicationClassLoader
        }.start()
      }
    }

    private fun fallbackDispatcher(): Executor {
      val applicationClassLoader = Thread.currentThread().contextClassLoader
      return Executor { drain ->
        ForkJoinPool.commonPool().execute {
          val thread = Thread.currentThread()
          val previous = thread.contextClassLoader
          try {
            thread.contextClassLoader = applicationClassLoader
            drain.run()
          } finally {
            thread.contextClassLoader = previous
          }
        }
      }
    }

    private fun requestScoped(action: Runnable) {
      val context = Arc.container().requestContext()
      val activate = !context.isActive
      if (activate) context.activate()
      try {
        action.run()
      } finally {
        if (activate) context.terminate()
      }
    }
  }
}
