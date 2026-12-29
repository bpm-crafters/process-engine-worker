package dev.bpmcrafters.processengine.worker.quarkus.deployment

import dev.bpmcrafters.processengine.worker.quarkus.WorkerConfig
import io.quarkus.deployment.builditem.ConfigurationBuildItem
import io.quarkus.deployment.configuration.BuildTimeConfigurationReader
import io.smallrye.config.PropertiesConfigSource
import io.smallrye.config.SmallRyeConfigBuilder
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.spi.ConfigSource
import org.junit.jupiter.api.Test

class ExceptionBackoffProcessorTest {
  @Test
  fun registersOnlyConfiguredClassNamesWithoutResolvingClassesOrDelays() {
    val resource = requireNotNull(javaClass.getResource("/native-exception-backoff.properties"))
    val metadata = requireNotNull(ExceptionBackoffProcessor().registerConfiguredExceptions(config(PropertiesConfigSource(resource))))

    assertThat(metadata.classNames).containsExactlyInAnyOrder(
      "example.CanonicalException", "example.LegacyException", "example.Outer\$ProfileException"
    )
    assertThat(metadata.isConstructors).isFalse()
    assertThat(metadata.isPublicConstructors).isFalse()
    assertThat(metadata.isQueryConstructors).isFalse()
    assertThat(metadata.isMethods).isFalse()
    assertThat(metadata.isQueryMethods).isFalse()
    assertThat(metadata.isFields).isFalse()
    assertThat(metadata.isClasses).isFalse()
  }

  @Test
  fun doesNotProduceMetadataWithoutBackoffConfiguration() {
    assertThat(ExceptionBackoffProcessor().registerConfiguredExceptions(config())).isNull()
  }

  private fun config(vararg sources: ConfigSource): ConfigurationBuildItem {
    val reader = BuildTimeConfigurationReader(listOf(WorkerConfig::class.java))
    val buildConfig = SmallRyeConfigBuilder().withProfiles(listOf("prod")).withSources(*sources).build()
    return ConfigurationBuildItem(reader.readConfiguration(buildConfig))
  }
}
