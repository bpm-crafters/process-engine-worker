package dev.bpmcrafters.processengineapi.quarkus.lifecycle

import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase
import dev.bpmcrafters.processengineapi.task.TaskSubscriptionApi

/** A named portable lifecycle phase, published as a synchronous CDI event. */
abstract class ProcessEngineApiLifecycleEvent(private val phase: Int) {
  fun getPhase(): Int = phase
}

class ProcessApplicationInfrastructureReadyEvent : ProcessEngineApiLifecycleEvent(ProcessApplicationPhase.INFRASTRUCTURE_READY)

class TaskSubscriptionRegistrationEvent(private val taskSubscriptionApi: TaskSubscriptionApi) :
  ProcessEngineApiLifecycleEvent(ProcessApplicationPhase.SUBSCRIPTION_REGISTRATION) {
  fun getTaskSubscriptionApi(): TaskSubscriptionApi = taskSubscriptionApi
}

class TaskSubscriptionsRegisteredEvent : ProcessEngineApiLifecycleEvent(ProcessApplicationPhase.SUBSCRIPTIONS_REGISTERED)

class ProcessApplicationRunningEvent : ProcessEngineApiLifecycleEvent(ProcessApplicationPhase.RUNNING)

class ProcessApplicationStoppingEvent : ProcessEngineApiLifecycleEvent(ProcessApplicationPhase.STOPPING)

class ProcessApplicationStoppedEvent : ProcessEngineApiLifecycleEvent(ProcessApplicationPhase.STOPPED)
