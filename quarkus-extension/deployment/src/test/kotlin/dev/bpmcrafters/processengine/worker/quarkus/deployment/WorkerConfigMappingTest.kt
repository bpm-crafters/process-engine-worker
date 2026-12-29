package dev.bpmcrafters.processengine.worker.quarkus.deployment

import dev.bpmcrafters.processengine.worker.quarkus.WorkerConfig
import io.smallrye.config.ConfigValidationException
import io.smallrye.config.PropertiesConfigSource
import io.smallrye.config.SmallRyeConfigBuilder
import io.smallrye.config.source.yaml.YamlConfigSource
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.config.spi.ConfigSource
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

class WorkerConfigMappingTest {
  @Test
  fun strictlyMapsQuotedExceptionKeyFromProperties() {
    val resource = requireNotNull(javaClass.getResource("/worker-exception-backoff.properties"))
    val mapping = strictMapping(PropertiesConfigSource(resource))
    assertThat(mapping.backoffExceptions()).containsExactlyEntriesOf(mapOf("java.net.ConnectException" to Duration.ofSeconds(10)))
  }

  @Test
  fun strictlyMapsBracketedExceptionKeyFromYaml() {
    val yaml = """
      dev:
        bpm-crafters:
          process-api:
            worker:
              backoff-exceptions:
                "[java.net.ConnectException]": PT10S
    """.trimIndent()
    val mapping = strictMapping(YamlConfigSource("worker-exception-backoff.yaml", yaml))
    assertThat(mapping.backoffExceptions()).containsExactlyEntriesOf(mapOf("[java.net.ConnectException]" to Duration.ofSeconds(10)))
  }

  @Test
  fun mapsAbsentExceptionBackoffToEmptyMap() {
    assertThat(strictMapping().backoffExceptions()).isEmpty()
  }

  @Test
  fun reportsTheExceptionKeyAndInvalidDuration(@TempDir directory: Path) {
    val key = """dev.bpm-crafters.process-api.worker.backoff-exceptions."java.net.ConnectException""""
    val invalidDuration = "not-a-duration"
    val file = Files.writeString(directory.resolve("invalid-backoff.properties"), "$key=$invalidDuration\n")

    assertThatThrownBy { strictMapping(PropertiesConfigSource(file.toUri().toURL())) }
      .isInstanceOf(ConfigValidationException::class.java)
      .hasMessageContaining(key)
      .hasMessageContaining(invalidDuration)
  }

  private fun strictMapping(vararg sources: ConfigSource): WorkerConfig =
    SmallRyeConfigBuilder()
      .addDiscoveredConverters()
      .withMapping(WorkerConfig::class.java)
      .withValidateUnknown(true)
      .withSources(*sources)
      .build()
      .getConfigMapping(WorkerConfig::class.java)
}
