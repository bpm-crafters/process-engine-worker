package dev.bpmcrafters.processengine.worker.quarkus.deployment

import dev.bpmcrafters.processengine.worker.quarkus.ExceptionBackoffConfig
import io.quarkus.deployment.annotations.BuildStep
import io.quarkus.deployment.builditem.ConfigurationBuildItem
import io.quarkus.deployment.builditem.nativeimage.ReflectiveClassBuildItem
import io.quarkus.deployment.pkg.steps.NativeOrNativeSourcesBuild
import io.smallrye.config.common.utils.StringUtil

class ExceptionBackoffProcessor {
  @BuildStep(onlyIf = [NativeOrNativeSourcesBuild::class])
  fun registerConfiguredExceptions(configuration: ConfigurationBuildItem): ReflectiveClassBuildItem? {
    val prefix = "${ExceptionBackoffConfig.PROPERTY}."
    // Quarkus records packaged runtime properties, including profile-qualified ones.
    val names = configuration.readResult.runTimeValues.keys.asSequence()
      .map { if (it.startsWith('%')) it.substringAfter('.') else it }
      .filter { it.startsWith(prefix) }
      .mapNotNull { ExceptionBackoffConfig.classNameOrNull(StringUtil.unquoted(it.removePrefix(prefix))) }
      .toSortedSet()
    if (names.isEmpty()) return null

    return ReflectiveClassBuildItem.builder(names)
      .constructors(false)
      .reason(ExceptionBackoffConfig.PROPERTY)
      .build()
  }
}
