package dev.bpmcrafters.processengine.worker.quarkus.deployment

import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycle
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase
import dev.bpmcrafters.processengineapi.task.ServiceTaskCompletionApi
import dev.bpmcrafters.processengineapi.task.TaskSubscriptionApi
import io.quarkus.test.QuarkusExtensionTest
import jakarta.enterprise.inject.Produces
import jakarta.inject.Inject
import jakarta.inject.Singleton
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension

private const val LIFECYCLE_ENABLED = "dev.bpm-crafters.process-api.lifecycle.enabled"
private const val COMPLETION_REQUIRED = "Active process engine workers require exactly one CDI bean of type dev.bpmcrafters.processengineapi.task.ServiceTaskCompletionApi"

class LifecycleDisabledWithWorkersTest {
  companion object {
    @JvmField @RegisterExtension
    val APP = QuarkusExtensionTest().withApplicationRoot {
      it.addClasses(DisabledWorkerTest.UnusedWorker::class.java, NoWorkersTest.UnusedClients::class.java)
    }.overrideRuntimeConfigKey(LIFECYCLE_ENABLED, "false")
      .assertException { assertThat(it).hasStackTraceContaining("An active CDI integration requires the process application lifecycle") }
  }

  @Test
  fun cannotDisableLifecycleWhileWorkerRegistrationIsEnabled() = Unit
}

class LifecycleExplicitOptInTest {
  companion object {
    @JvmField @RegisterExtension
    val APP = QuarkusExtensionTest().withApplicationRoot {
      it.addClasses(
        WorkerExtensionTest.Engine::class.java, DisabledWorkerTest.UnusedWorker::class.java,
        WorkerExtensionTest.TestSubscription::class.java, WorkerExtensionTest.TestMetadata::class.java,
        AmbiguousCompletionClientTest.CompletionProducers::class.java
      )
    }.overrideRuntimeConfigKey(LIFECYCLE_ENABLED, "true")
      .overrideRuntimeConfigKey("dev.bpm-crafters.process-api.worker.register-process-workers", "false")
  }

  @Inject lateinit var lifecycle: ProcessApplicationLifecycle
  @Inject lateinit var engine: WorkerExtensionTest.Engine

  @Test
  fun explicitLifecycleOptInDoesNotEnableRegistration() {
    assertThat(lifecycle.getPhase()).isEqualTo(ProcessApplicationPhase.RUNNING)
    assertThat(engine.subscriptions).isEmpty()
  }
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
