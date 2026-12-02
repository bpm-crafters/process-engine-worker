package dev.bpmcrafters.processengineapi.quarkus.lifecycle

import dev.bpmcrafters.processengineapi.Empty
import dev.bpmcrafters.processengineapi.MetaInfo
import dev.bpmcrafters.processengineapi.MetaInfoAware
import dev.bpmcrafters.processengineapi.impl.lifecycle.DefaultProcessApplicationLifecycle
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycle
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycleContext
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycleParticipant
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase.Companion.INFRASTRUCTURE_READY
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase.Companion.NOT_STARTED
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase.Companion.RUNNING
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase.Companion.STOPPED
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase.Companion.STOPPING
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase.Companion.SUBSCRIPTIONS_REGISTERED
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase.Companion.SUBSCRIPTION_REGISTRATION
import dev.bpmcrafters.processengineapi.lifecycle.TaskSubscriptionRegistrationContext
import dev.bpmcrafters.processengineapi.task.SubscribeForTaskCmd
import dev.bpmcrafters.processengineapi.task.TaskSubscription
import dev.bpmcrafters.processengineapi.task.TaskSubscriptionApi
import dev.bpmcrafters.processengineapi.task.UnsubscribeFromTaskCmd
import io.quarkus.runtime.StartupEvent
import io.quarkus.test.QuarkusExtensionTest
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import jakarta.annotation.Priority
import jakarta.enterprise.context.Dependent
import jakarta.enterprise.event.Observes
import jakarta.inject.Inject
import jakarta.inject.Singleton
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class StandaloneLifecycleTest {
  companion object {
    @JvmField @RegisterExtension
    val APP = QuarkusExtensionTest().withApplicationRoot {
      it.addClasses(SubscriptionClient::class.java, StandaloneClient::class.java, Audit::class.java, Between::class.java)
    }
  }

  @Inject lateinit var driver: QuarkusProcessApplicationLifecycleDriver
  @Inject lateinit var lifecycle: ProcessApplicationLifecycle
  @Inject lateinit var audit: Audit

  @Test
  fun projectsSynchronousNamedPhasesAndRetainsTheExactDependentClientUntilStoppedObserversReturn() {
    assertThat(lifecycle).isInstanceOf(DefaultProcessApplicationLifecycle::class.java)
    assertThat(lifecycle.getPhase()).isEqualTo(RUNNING)
    assertThat(audit.phases).containsExactly(INFRASTRUCTURE_READY, INFRASTRUCTURE_READY + 10, SUBSCRIPTION_REGISTRATION, SUBSCRIPTIONS_REGISTERED, RUNNING)
    assertThat(audit.threads.distinct()).hasSize(1)
    assertThat(audit.registering).isSameAs(audit.created)
    driver.startLifecycle()
    assertThat(audit.phases).hasSize(5)

    driver.stopLifecycle()
    driver.stopLifecycle()
    assertThat(lifecycle.getPhase()).isEqualTo(STOPPED)
    assertThat(audit.phases.takeLast(2)).containsExactly(STOPPING, STOPPED)
    assertThat(audit.threads.takeLast(2)).containsExactly(Thread.currentThread(), Thread.currentThread())
    assertThat(audit.disposed).isEqualTo(1)
    assertThatThrownBy(driver::startLifecycle).hasMessageContaining("already entered shutdown")
  }

  @Singleton
  class Audit {
    val phases = mutableListOf<Int>()
    val threads = mutableListOf<Thread>()
    var disposed = 0
    lateinit var created: TaskSubscriptionApi
    lateinit var registering: TaskSubscriptionApi

    fun phase(@Observes event: ProcessEngineApiLifecycleEvent) {
      assertThat(disposed).isZero()
      record(event.getPhase())
      if (event is TaskSubscriptionRegistrationEvent) registering = event.getTaskSubscriptionApi()
    }

    fun record(phase: Int) {
      phases.add(phase)
      threads.add(Thread.currentThread())
    }
  }

  @Singleton
  class Between : ProcessApplicationLifecycleParticipant {
    @Inject lateinit var audit: Audit
    override fun getPhase(): Int = INFRASTRUCTURE_READY + 10
    override fun onPhase(context: ProcessApplicationLifecycleContext) {
      audit.record(context.getPhase())
    }
  }

  @Dependent
  class StandaloneClient : SubscriptionClient() {
    @Inject lateinit var audit: Audit
    @Inject lateinit var driver: QuarkusProcessApplicationLifecycleDriver

    @PostConstruct
    fun created() {
      audit.created = this
    }

    @PreDestroy
    fun dispose() {
      driver.stopLifecycle()
      audit.disposed++
    }
  }
}

class CustomLifecycleTest {
  companion object {
    @JvmField @RegisterExtension
    val APP = QuarkusExtensionTest().withApplicationRoot {
      it.addClasses(SubscriptionClient::class.java, Client::class.java, CustomCoordinator::class.java)
    }
  }

  @Inject lateinit var driver: QuarkusProcessApplicationLifecycleDriver
  @Inject lateinit var lifecycle: CustomCoordinator
  @Inject lateinit var client: Client

  @Test
  fun usesApplicationCoordinatorAndAcceptsCustomEffectiveRunningPhase() {
    assertThat(lifecycle.getPhase()).isEqualTo(RUNNING + 30)
    assertThat(lifecycle.context.getTaskSubscriptionApi()).isSameAs(client)
    driver.stopLifecycle()
    assertThat(lifecycle.requests).containsExactly(RUNNING, STOPPING, STOPPED)
  }

  @Singleton
  class Client : SubscriptionClient()

  @Singleton
  class CustomCoordinator private constructor(private val delegate: ProcessApplicationLifecycle) :
    ProcessApplicationLifecycle by delegate {
    @Inject constructor() : this(DefaultProcessApplicationLifecycle())

    val requests = mutableListOf<Int>()
    lateinit var context: TaskSubscriptionRegistrationContext

    override fun transitionTo(phase: Int, registrationContext: TaskSubscriptionRegistrationContext) {
      requests.add(phase)
      context = registrationContext
      delegate.transitionTo(phase + 30, registrationContext)
    }

    override fun transitionTo(phase: Int) {
      requests.add(phase)
      delegate.transitionTo(phase)
    }
  }
}

class NoSubscriptionClientTest {
  companion object {
    @JvmField @RegisterExtension
    val APP = QuarkusExtensionTest().withApplicationRoot {
      it.addClasses(SubscriptionClient::class.java, NamedClient::class.java, Special::class.java)
    }
  }

  @Inject lateinit var driver: QuarkusProcessApplicationLifecycleDriver
  @Inject lateinit var lifecycle: ProcessApplicationLifecycle

  @Test
  fun skipsWhenOnlyNonDefaultClientExists() {
    driver.startLifecycle()
    driver.stopLifecycle()
    assertThat(lifecycle.getPhase()).isEqualTo(NOT_STARTED)
  }

  @Singleton
  @Special
  class NamedClient : SubscriptionClient() {
    @PostConstruct
    fun failIfInstantiated() {
      error("The qualified client must not be instantiated")
    }
  }

  @jakarta.inject.Qualifier
  annotation class Special
}

class AmbiguousSubscriptionClientTest {
  companion object {
    @JvmField @RegisterExtension
    val APP = QuarkusExtensionTest().withApplicationRoot {
      it.addClasses(SubscriptionClient::class.java, CustomLifecycleTest.Client::class.java, OtherClient::class.java)
    }.assertException {
      assertThat(it).hasStackTraceContaining("Process application lifecycle requires exactly one @Default CDI bean of type")
    }
  }

  @Test
  fun rejectsAmbiguityInsteadOfSkipping() = Unit

  @Singleton
  class OtherClient : SubscriptionClient()
}

class LifecycleRollbackTest {
  companion object {
    @JvmField @RegisterExtension
    val APP = QuarkusExtensionTest().withApplicationRoot {
      it.addClasses(SubscriptionClient::class.java, Client::class.java, FailingObservers::class.java)
    }.assertException {
      assertThat(it).hasStackTraceContaining("registration failed")
        .hasStackTraceContaining("Suppressed: java.lang.IllegalStateException: One or more lifecycle participants failed during shutdown")
        .hasStackTraceContaining("stopping callback failed")
        .hasStackTraceContaining("stopped callback failed")
    }
  }

  @Test
  fun preservesStartupFailureAndAggregatesBothShutdownPhases() = Unit

  @Dependent
  class Client : SubscriptionClient()

  @Singleton
  class FailingObservers {
    private var stopping = false

    fun failRegistration(@Observes event: TaskSubscriptionRegistrationEvent) {
      error("registration failed")
    }

    fun failStopping(@Observes event: ProcessApplicationStoppingEvent) {
      stopping = true
      throw AssertionError("stopping callback failed")
    }

    fun failStopped(@Observes event: ProcessApplicationStoppedEvent) {
      assertThat(stopping).isTrue()
      error("stopped callback failed")
    }
  }
}

class ReentrantStartupShutdownTest {
  companion object {
    @JvmField @RegisterExtension
    val APP = QuarkusExtensionTest().withApplicationRoot {
      it.addClasses(SubscriptionClient::class.java, CustomLifecycleTest.Client::class.java, StopDuringRegistration::class.java)
    }.assertException {
      assertThat(it).hasStackTraceContaining("Process application lifecycle shutdown was requested during startup")
        .hasStackTraceContaining("stopped after registration")
    }
  }

  @Test
  fun reentrantStopDuringRegistrationCannotReportHealthyStartup() = Unit

  @Singleton
  class StopDuringRegistration {
    @Inject lateinit var driver: QuarkusProcessApplicationLifecycleDriver

    fun requestStop(@Observes event: TaskSubscriptionRegistrationEvent) {
      driver.stopLifecycle()
    }

    fun finished(@Observes event: ProcessApplicationStoppedEvent) {
      error("stopped after registration")
    }
  }
}

class DeferredRollbackFailureTest {
  companion object {
    @JvmField @RegisterExtension
    val APP = QuarkusExtensionTest().withApplicationRoot {
      it.addClasses(SubscriptionClient::class.java, CustomLifecycleTest.Client::class.java, Rollback::class.java)
    }.assertException {
      assertThat(it).hasStackTraceContaining("deferred rollback verified")
    }
  }

  @Test
  fun recordsLateCleanupFailureOnOriginalStartupFailure() = Unit

  @Singleton
  class Rollback : LifecycleShutdownParticipant {
    @Inject lateinit var driver: QuarkusProcessApplicationLifecycleDriver
    private val transactionsReleased = CompletableFuture<Void>()
    private val original = IllegalStateException("startup failure")
    private val lateFailure = IllegalStateException("deferred cleanup failure")

    fun startManually(@Observes @Priority(QuarkusProcessApplicationLifecycleDriver.STARTUP_PRIORITY - 1) event: StartupEvent) {
      val executor = Executors.newSingleThreadExecutor()
      try {
        val started = executor.submit<Throwable> { catchThrowable(driver::startLifecycle) }
        assertThat(started.get(5, TimeUnit.SECONDS)).isSameAs(original)
        assertThat(original.suppressed).isEmpty()
        transactionsReleased.complete(null)
        val stopped = executor.submit<Throwable> { catchThrowable(driver::stopLifecycle) }
        assertThat(stopped.get(5, TimeUnit.SECONDS)).isSameAs(lateFailure)
        assertThat(original.suppressed).containsExactly(lateFailure)
      } finally {
        transactionsReleased.complete(null)
        executor.shutdownNow()
      }
      error("deferred rollback verified")
    }

    fun failRegistration(@Observes event: TaskSubscriptionRegistrationEvent) {
      throw original
    }

    override fun beginShutdown(): LifecycleShutdownBarrier =
      LifecycleShutdownBarrier(CompletableFuture.completedFuture(null), transactionsReleased) { throw lateFailure }
  }
}

class ShutdownProbeFailureTest {
  companion object {
    @JvmField @RegisterExtension
    val APP = QuarkusExtensionTest().withApplicationRoot {
      it.addClasses(SubscriptionClient::class.java, CustomLifecycleTest.Client::class.java, ThrowingProbe::class.java)
    }
  }

  @Inject lateinit var driver: QuarkusProcessApplicationLifecycleDriver
  @Inject lateinit var probe: ThrowingProbe

  @Test
  fun probeFailureDoesNotStrandCleanupAndIsReportedToRepeatCallers() {
    val executor = Executors.newSingleThreadExecutor()
    try {
      val repeatedStart = executor.submit { driver.startLifecycle() }
      repeatedStart.get(5, TimeUnit.SECONDS)
      val first = executor.submit<Throwable> { catchThrowable(driver::stopLifecycle) }
      assertThat(first.get(5, TimeUnit.SECONDS)).isSameAs(probe.failure)
      probe.stopped.get(5, TimeUnit.SECONDS)
      val repeat = executor.submit<Throwable> { catchThrowable(driver::stopLifecycle) }
      assertThat(repeat.get(5, TimeUnit.SECONDS)).isSameAs(probe.failure)
      assertThat(probe.cleanups).hasValue(1)
    } finally {
      executor.shutdownNow()
    }
  }

  @Singleton
  class ThrowingProbe : LifecycleShutdownParticipant {
    private val calls = AtomicInteger()
    val cleanups = AtomicInteger()
    val stopped = CompletableFuture<Void>()
    val failure = IllegalStateException("shutdown callback probe failed")

    override fun isShutdownCallback(): Boolean {
      if (calls.incrementAndGet() == 1) throw failure
      return false
    }

    override fun beginShutdown(): LifecycleShutdownBarrier {
      val done = CompletableFuture.completedFuture<Void>(null)
      return LifecycleShutdownBarrier(done, done) { cleanups.incrementAndGet() }
    }

    fun stopped(@Observes event: ProcessApplicationStoppedEvent) {
      assertThat(cleanups).hasValue(1)
      stopped.complete(null)
    }
  }
}

abstract class SubscriptionClient : TaskSubscriptionApi {
  override fun subscribeForTask(cmd: SubscribeForTaskCmd): CompletableFuture<TaskSubscription> =
    throw AssertionError("Unexpected subscription")

  override fun unsubscribe(cmd: UnsubscribeFromTaskCmd): CompletableFuture<Empty> =
    throw AssertionError("Unexpected unsubscribe")

  override fun getSupportedRestrictions(): Set<String> = emptySet()
  override fun meta(instance: MetaInfoAware): MetaInfo = throw AssertionError("Unexpected metadata lookup")
}
