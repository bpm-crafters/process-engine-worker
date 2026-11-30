package dev.bpmcrafters.processengineapi.quarkus.lifecycle

import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycleContext
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycleParticipant
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase.Companion.INFRASTRUCTURE_READY
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase.Companion.RUNNING
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase.Companion.STOPPED
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase.Companion.STOPPING
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase.Companion.SUBSCRIPTIONS_REGISTERED
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase.Companion.SUBSCRIPTION_REGISTRATION
import dev.bpmcrafters.processengineapi.lifecycle.TaskSubscriptionRegistrationContext
import jakarta.enterprise.event.Event

internal fun Event<ProcessEngineApiLifecycleEvent>.publishers() = listOf(
  phaseParticipant(INFRASTRUCTURE_READY) { firePhase(ProcessApplicationInfrastructureReadyEvent()) },
  phaseParticipant(SUBSCRIPTION_REGISTRATION) {
    val registration = it as TaskSubscriptionRegistrationContext
    firePhase(TaskSubscriptionRegistrationEvent(registration.getTaskSubscriptionApi()))
  },
  phaseParticipant(SUBSCRIPTIONS_REGISTERED) { firePhase(TaskSubscriptionsRegisteredEvent()) },
  phaseParticipant(RUNNING) { firePhase(ProcessApplicationRunningEvent()) },
  phaseParticipant(STOPPING) { firePhase(ProcessApplicationStoppingEvent()) },
  phaseParticipant(STOPPED) { firePhase(ProcessApplicationStoppedEvent()) }
)

private fun <T : ProcessEngineApiLifecycleEvent> Event<ProcessEngineApiLifecycleEvent>.firePhase(event: T) =
  select(event.javaClass).fire(event)

internal fun phaseParticipant(phase: Int, action: (ProcessApplicationLifecycleContext) -> Unit) =
  object : ProcessApplicationLifecycleParticipant {
    override fun getPhase(): Int = phase
    override fun onPhase(context: ProcessApplicationLifecycleContext) {
      try {
        action(context)
      } catch (error: Error) {
        // The portable coordinator isolates Exceptions; keep a fatal observer from skipping cleanup.
        throw LifecycleParticipantError(error)
      }
    }
  }

internal class LifecycleParticipantError(error: Error) : RuntimeException(error)
