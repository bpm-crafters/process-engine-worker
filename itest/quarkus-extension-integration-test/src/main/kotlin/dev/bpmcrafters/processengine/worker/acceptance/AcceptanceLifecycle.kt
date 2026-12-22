package dev.bpmcrafters.processengine.worker.acceptance

import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycleContext
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycleParticipant
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.ProcessApplicationInfrastructureReadyEvent
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.ProcessApplicationRunningEvent
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.TaskSubscriptionRegistrationEvent
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.TaskSubscriptionsRegisteredEvent
import jakarta.enterprise.event.Observes
import jakarta.inject.Inject
import jakarta.inject.Singleton

@Singleton
class AcceptanceLifecycleObservers @Inject constructor(private val engine: EngineFixture) {
  fun infrastructureReady(@Observes event: ProcessApplicationInfrastructureReadyEvent) {
    engine.recordPhase(event.context.getPhase())
  }

  fun register(@Observes event: TaskSubscriptionRegistrationEvent) {
    engine.recordPhase(event.context.getPhase())
    engine.recordRegistrationApi(event.context.getTaskSubscriptionApi())
  }

  fun registered(@Observes event: TaskSubscriptionsRegisteredEvent) {
    engine.recordPhase(event.context.getPhase())
  }

  fun running(@Observes event: ProcessApplicationRunningEvent) {
    engine.recordPhase(event.context.getPhase())
    engine.activateDelivery()
  }
}

@Singleton
class AcceptanceBeforeRegistrationParticipant @Inject constructor(private val engine: EngineFixture) :
  ProcessApplicationLifecycleParticipant {
  override fun getPhase(): Int = ProcessApplicationPhase.SUBSCRIPTION_REGISTRATION - 1

  override fun onPhase(context: ProcessApplicationLifecycleContext) {
    engine.recordParticipantPhase(context.getPhase())
    engine.recordTopicsBeforeRegistration()
  }
}

@Singleton
class AcceptanceAfterRegistrationParticipant @Inject constructor(private val engine: EngineFixture) :
  ProcessApplicationLifecycleParticipant {
  override fun getPhase(): Int = ProcessApplicationPhase.SUBSCRIPTION_REGISTRATION + 1

  override fun onPhase(context: ProcessApplicationLifecycleContext) {
    engine.recordParticipantPhase(context.getPhase())
    engine.recordRegisteredTopics()
  }
}

/** Not injected by the application: the bridge must find this participant through CDI. */
@Singleton
class AcceptanceRunningParticipant @Inject constructor(private val engine: EngineFixture) : ProcessApplicationLifecycleParticipant {
  override fun getPhase(): Int = ProcessApplicationPhase.RUNNING

  override fun onPhase(context: ProcessApplicationLifecycleContext) {
    engine.recordParticipantPhase(context.getPhase())
  }
}
