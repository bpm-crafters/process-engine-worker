package dev.bpmcrafters.processengine.worker.quarkus.lifecyclereload

import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase.Companion.INFRASTRUCTURE_READY
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase.Companion.NOT_STARTED
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase.Companion.RUNNING
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase.Companion.STOPPED
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase.Companion.STOPPING
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase.Companion.SUBSCRIPTIONS_REGISTERED
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase.Companion.SUBSCRIPTION_REGISTRATION
import io.quarkus.bootstrap.app.CuratedApplication
import io.quarkus.deployment.dev.DevModeMain
import io.quarkus.test.QuarkusDevModeTest
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatExceptionOfType
import org.jboss.shrinkwrap.api.asset.StringAsset
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.extension.RegisterExtension
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException

class WorkerLifecycleDevModeTest {
  companion object {
    @JvmField
    @RegisterExtension
    val APP = QuarkusDevModeTest().withApplicationRoot {
      it.addClasses(ReloadEngine::class.java, ReloadWorker::class.java, ReloadTrace::class.java,
        ReloadEngine.Subscription::class.java, ReloadEngine.Metadata::class.java)
        .addAsResource(StringAsset("quarkus.http.port=0"), "application.properties")
    }

    @JvmStatic
    @AfterAll
    fun clearTrace() = ReloadTrace.clear()
  }

  @Test
  @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  fun devModeRestartWaitsForForeignBorrowedTransactionBeforeDestroyingOldContext() {
    val scanner = Executors.newSingleThreadExecutor {
      Thread(it, "lifecycle-reload-scanner").apply { isDaemon = true }
    }
    try {
      ReloadTrace.await("1:owner-accepted", 10)
      assertThat(ReloadTrace.events()).containsExactlyElementsOf(startup(1) + listOf("1:borrowed-invoked", "1:owner-accepted"))

      val restart = scanner.submit(Runnable(::forceDevModeRestart))
      ReloadTrace.await("1:phase:$STOPPING", 10)
      ReloadTrace.await("1:unsubscribe", 10)
      assertThatExceptionOfType(TimeoutException::class.java).isThrownBy { restart.get(500, MILLISECONDS) }
      assertThat(ReloadTrace.events()).doesNotContain(
        "1:phase:$STOPPED", "1:client-disposed", "2:before:$NOT_STARTED", "1:owner-committing"
      )

      ReloadTrace.record(ReloadTrace.ALLOW_COMMIT)
      ReloadTrace.await("1:owner-committed", 10)
      restart.get(15, SECONDS)
      assertRestartOrdering()
    } finally {
      ReloadTrace.record(ReloadTrace.ALLOW_COMMIT)
      scanner.shutdown()
      try {
        ReloadTrace.await("1:owner-finished", 10)
        assertThat(scanner.awaitTermination(15, SECONDS)).isTrue()
      } finally {
        scanner.shutdownNow()
      }
    }
  }

  private fun assertRestartOrdering() {
    val events = ReloadTrace.events()
    val exchange = setOf(ReloadTrace.ALLOW_COMMIT, "1:borrowed-invoked", "1:owner-accepted",
      "1:owner-committing", "1:owner-committed", "1:owner-finished", "1:unsubscribe")
    assertThat(events.filterNot { it in exchange }).containsExactlyElementsOf(
      startup(1) + listOf("1:phase:$STOPPING", "1:phase:$STOPPED", "1:client-disposed") + startup(2)
    )
    assertThat(events.filter { it.endsWith(":unsubscribe") }).containsExactly("1:unsubscribe")
    assertThat(events).containsSubsequence(
      "1:unsubscribe", "1:owner-committing", "1:phase:$STOPPED", "1:client-disposed", "2:phase:$RUNNING"
    )
  }

  private fun startup(generation: Int) = listOf(
    "before:$NOT_STARTED", "phase:$INFRASTRUCTURE_READY", "phase:$SUBSCRIPTION_REGISTRATION", "subscribe",
    "phase:$SUBSCRIPTIONS_REGISTERED", "phase:$RUNNING", "ready:$RUNNING", "complete:reload-$generation:handled"
  ).map { "$generation:$it" }

  private fun forceDevModeRestart() {
    // Drive the real dev-mode scanner synchronously; no watched files or HTTP traffic are needed.
    val main = QuarkusDevModeTest::class.java.getDeclaredField("devModeMain").apply { isAccessible = true }.get(APP)
    val curated = DevModeMain::class.java.getDeclaredField("curatedApplication").apply { isAccessible = true }
      .get(main) as CuratedApplication
    val loader = curated.augmentClassLoader
    val updates = loader.loadClass("io.quarkus.deployment.dev.RuntimeUpdatesProcessor")
    val processor = requireNotNull(updates.getField("INSTANCE").get(null))
    val thread = Thread.currentThread()
    val previousLoader = thread.contextClassLoader
    try {
      thread.contextClassLoader = loader
      val bool = Boolean::class.javaPrimitiveType
      assertThat(updates.getMethod("doScan", bool, bool).invoke(processor, true, true)).isEqualTo(true)
      assertThat(updates.getMethod("getDeploymentProblem").invoke(processor) as Throwable?).isNull()
    } finally {
      thread.contextClassLoader = previousLoader
    }
  }
}
