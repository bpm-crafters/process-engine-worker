package dev.bpmcrafters.processengine.worker.quarkus.deployment

import dev.bpmcrafters.processengineapi.MetaInfoAware
import dev.bpmcrafters.processengineapi.impl.lifecycle.DefaultProcessApplicationLifecycle
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycle
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycleContext
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycleParticipant
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase
import dev.bpmcrafters.processengineapi.lifecycle.TaskSubscriptionRegistrationContext
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.TaskSubscriptionRegistrationEvent
import dev.bpmcrafters.processengineapi.task.ServiceTaskCompletionApi
import dev.bpmcrafters.processengineapi.task.SubscribeForTaskCmd
import dev.bpmcrafters.processengineapi.task.TaskSubscriptionApi
import dev.bpmcrafters.processengineapi.task.UnsubscribeFromTaskCmd
import io.quarkus.test.QuarkusExtensionTest
import jakarta.enterprise.event.Observes
import jakarta.enterprise.inject.Produces
import jakarta.inject.Inject
import jakarta.inject.Singleton
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension

private const val COMPLETION_REQUIRED = "Active process engine workers require exactly one CDI bean of type dev.bpmcrafters.processengineapi.task.ServiceTaskCompletionApi"

class StandaloneLifecycleWithDisabledWorkersTest {
  companion object {
    @JvmField @RegisterExtension
    val APP = QuarkusExtensionTest().withApplicationRoot {
      it.addClasses(
        DisabledWorkerTest.UnusedWorker::class.java, PassiveSubscriptionClient::class.java,
        NoWorkersTest.UnusedCompletionClient::class.java
      )
    }.overrideRuntimeConfigKey("dev.bpm-crafters.process-api.worker.enabled", "false")
  }

  @Inject lateinit var lifecycle: ProcessApplicationLifecycle
  @Inject lateinit var engine: PassiveSubscriptionClient

  @Test
  fun standaloneLifecycleStartsWithoutRegisteringDisabledWorkersOrResolvingCompletion() {
    assertThat(lifecycle.getPhase()).isEqualTo(ProcessApplicationPhase.RUNNING)
    assertThat(engine.registrationClient).isSameAs(engine)
  }
}

class StandaloneLifecycleWithoutRegistrationTest {
  companion object {
    @JvmField @RegisterExtension
    val APP = QuarkusExtensionTest().withApplicationRoot {
      it.addClasses(
        PassiveSubscriptionClient::class.java, DisabledWorkerTest.UnusedWorker::class.java,
        AmbiguousCompletionClientTest.CompletionProducers::class.java
      )
    }.overrideRuntimeConfigKey("dev.bpm-crafters.process-api.worker.register-process-workers", "false")
  }

  @Inject lateinit var lifecycle: ProcessApplicationLifecycle
  @Inject lateinit var engine: PassiveSubscriptionClient

  @Test
  fun standaloneLifecycleResolvesSubscriptionButIgnoresCompletionAmbiguityAndDoesNotRegister() {
    assertThat(lifecycle.getPhase()).isEqualTo(ProcessApplicationPhase.RUNNING)
    assertThat(engine.registrationClient).isSameAs(engine)
  }
}

class StandaloneLifecycleWithoutWorkersTest {
  companion object {
    @JvmField @RegisterExtension
    val APP = QuarkusExtensionTest().withApplicationRoot {
      it.addClasses(PassiveSubscriptionClient::class.java, NoWorkersTest.UnusedCompletionClient::class.java)
    }
  }

  @Inject lateinit var lifecycle: ProcessApplicationLifecycle
  @Inject lateinit var engine: PassiveSubscriptionClient

  @Test
  fun standaloneLifecycleStartsWithoutWorkersOrResolvingCompletion() {
    assertThat(lifecycle.getPhase()).isEqualTo(ProcessApplicationPhase.RUNNING)
    assertThat(engine.registrationClient).isSameAs(engine)
  }
}

class MissingWorkerRegistrationLifecycleTest {
  companion object {
    @JvmField @RegisterExtension
    val APP = QuarkusExtensionTest().withApplicationRoot {
      it.addClasses(
        DisabledWorkerTest.UnusedWorker::class.java, WorkerExtensionTest.Engine::class.java,
        SkipsRegistrationLifecycle::class.java
      )
    }.assertException { assertThat(it).hasStackTraceContaining("The process application lifecycle did not reach worker registration") }
  }

  @Test
  fun failsReadinessIfAnOverriddenCoordinatorSkippedRegistration() = Unit

  @Singleton
  class SkipsRegistrationLifecycle : ProcessApplicationLifecycle {
    private val delegate = DefaultProcessApplicationLifecycle()
    override fun getPhase() = delegate.getPhase()
    override fun transitionTo(phase: Int) = delegate.transitionTo(phase)
    override fun transitionTo(phase: Int, registration: TaskSubscriptionRegistrationContext) = delegate.transitionTo(phase, registration)
    override fun transitionTo(context: ProcessApplicationLifecycleContext) = delegate.transitionTo(context)

    override fun register(participant: ProcessApplicationLifecycleParticipant) {
      if (participant.getPhase() != ProcessApplicationPhase.SUBSCRIPTION_REGISTRATION) delegate.register(participant)
    }
  }
}

@Singleton
class PassiveSubscriptionClient : TaskSubscriptionApi {
  lateinit var registrationClient: TaskSubscriptionApi

  fun registration(@Observes event: TaskSubscriptionRegistrationEvent) {
    registrationClient = event.context.getTaskSubscriptionApi()
  }

  override fun subscribeForTask(command: SubscribeForTaskCmd) = error("Passive client must not register workers")
  override fun unsubscribe(command: UnsubscribeFromTaskCmd) = error("Passive client has no subscriptions")
  override fun getSupportedRestrictions() = emptySet<String>()
  override fun meta(instance: MetaInfoAware) = error("Metadata is not used by a passive client")
}

class MissingCompletionClientTest {
  companion object {
    @JvmField @RegisterExtension
    val APP = QuarkusExtensionTest().withApplicationRoot {
      it.addClasses(DisabledWorkerTest.UnusedWorker::class.java, SubscriptionProducer::class.java)
    }.assertException { assertThat(it).hasStackTraceContaining(COMPLETION_REQUIRED) }
  }

  @Test
  fun validatesCompletionBeforeCreatingSubscriptionClient() = Unit
}

class AmbiguousCompletionClientTest {
  companion object {
    @JvmField @RegisterExtension
    val APP = QuarkusExtensionTest().withApplicationRoot {
      it.addClasses(DisabledWorkerTest.UnusedWorker::class.java, SubscriptionProducer::class.java, CompletionProducers::class.java)
    }.assertException { assertThat(it).hasStackTraceContaining(COMPLETION_REQUIRED) }
  }

  @Test
  fun validatesCompletionAmbiguityBeforeCreatingSubscriptionClient() = Unit

  @Singleton
  class CompletionProducers {
    @Produces
    fun first(): ServiceTaskCompletionApi = error("Invalid completion producer must not be invoked")

    @Produces
    fun second(): ServiceTaskCompletionApi = error("Invalid completion producer must not be invoked")
  }
}

@Singleton
class SubscriptionProducer {
  @Produces
  fun subscriptions(): TaskSubscriptionApi = error("Completion preflight must not instantiate the subscription client")
}
