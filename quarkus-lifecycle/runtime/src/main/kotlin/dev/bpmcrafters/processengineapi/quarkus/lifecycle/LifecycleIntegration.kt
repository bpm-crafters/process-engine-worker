package dev.bpmcrafters.processengineapi.quarkus.lifecycle

import java.util.concurrent.CompletionStage

/** Optional CDI integration policy. Its checks must not instantiate engine clients. */
interface LifecycleActivation {
  fun requiresLifecycle(): Boolean
  fun validateRequiredClients()
}

/** CDI integration for consumers that still use engine resources after admission closes. */
interface LifecycleShutdownParticipant {
  /** Called during STOPPING. Close admission and initiate, but never wait for, drain. */
  fun beginShutdown(): LifecycleShutdownBarrier

  /**
   * Nonblocking caller probe. True on callbacks whose own return is required for shutdown.
   * If it throws, the driver reports the failure, continues shutdown, and does not wait on this caller.
   */
  fun isShutdownCallback(): Boolean = false

  /**
   * Nonblocking caller probe during container teardown only. True when the current thread owns
   * a pending transaction that this participant needs to retain its resources for.
   * The caller can still await drain but must return before its own transaction can finish.
   */
  fun ownsPendingShutdownTransaction(): Boolean = false
}

class LifecycleShutdownBarrier(
  /** Active calls and asynchronous unsubscribe, excluding caller-owned transactions. */
  val drained: CompletionStage<Void>,
  /** Caller-owned transaction synchronizations that still hold resources. */
  val transactionsReleased: CompletionStage<Void>,
  /** Invoked after both stages settle and before STOPPED, even if a stage failed. */
  val cleanup: Runnable
)
