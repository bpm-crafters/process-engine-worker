package dev.bpmcrafters.processengine.worker.quarkus

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.ConnectException
import java.time.Duration

class ExceptionBackoffConfigTest {
  private val loader = javaClass.classLoader

  @Test
  fun resolvesTheRawBracketedKeyFromTheYamlMapping() {
    // The literal YAML in WorkerConfigMappingTest maps to this raw key.
    val delays = mapOf("[java.net.ConnectException]" to Duration.ofSeconds(10))
    assertThat(resolveExceptionBackoffs(delays, loader))
      .containsExactlyEntriesOf(mapOf(ConnectException::class.java to Duration.ofSeconds(10)))
  }

  @Test
  fun resolvesBinaryNameWithoutInitializingClassAndAllowsZeroDelay() {
    val type = InitializationMustNotRun::class.java
    assertThat(resolveExceptionBackoffs(mapOf(type.name to Duration.ZERO), loader))
      .containsExactlyEntriesOf(mapOf(type to Duration.ZERO))
  }

  @ParameterizedTest
  @ValueSource(strings = [" ", "[]", "[java.net.ConnectException", "java.net.ConnectException]", "[[java.net.ConnectException]]"])
  fun rejectsBlankOrUnbalancedClassNames(rawName: String) {
    assertThatIllegalArgumentException()
      .isThrownBy { resolveExceptionBackoffs(mapOf(rawName to Duration.ZERO), loader) }
      .withMessageContaining("dev.bpm-crafters.process-api.worker.backoff-exceptions")
      .withMessageContaining("'$rawName'")
      .withMessageContaining("non-blank exception class name")
  }

  @Test
  fun rejectsMissingClass() {
    assertInvalidEntry("no.such.WorkerFailure", Duration.ZERO, "class not found")
  }

  @Test
  fun rejectsNonThrowableClass() {
    assertInvalidEntry("java.lang.String", Duration.ZERO, "must extend java.lang.Throwable")
  }

  @Test
  fun rejectsNegativeDelay() {
    assertInvalidEntry("java.net.ConnectException", Duration.ofSeconds(-1), "negative delay PT-1S")
  }

  @Test
  fun rejectsDuplicateNormalizedAliases() {
    val delays = mapOf("java.net.ConnectException" to Duration.ZERO, "[java.net.ConnectException]" to Duration.ofSeconds(10))
    assertThatIllegalArgumentException()
      .isThrownBy { resolveExceptionBackoffs(delays, loader) }
      .withMessageContaining("dev.bpm-crafters.process-api.worker.backoff-exceptions")
      .withMessageContaining("'java.net.ConnectException'")
      .withMessageContaining("'[java.net.ConnectException]'")
      .withMessageContaining("duplicate exception class")
  }

  private fun assertInvalidEntry(rawName: String, delay: Duration, diagnostic: String) {
    assertThatIllegalArgumentException()
      .isThrownBy { resolveExceptionBackoffs(mapOf(rawName to delay), loader) }
      .withMessageContaining("dev.bpm-crafters.process-api.worker.backoff-exceptions")
      .withMessageContaining("'$rawName'")
      .withMessageContaining(diagnostic)
  }

  private class InitializationMustNotRun : RuntimeException() {
    companion object {
      init {
        error("Configured exception classes must not be initialized")
      }
    }
  }
}
