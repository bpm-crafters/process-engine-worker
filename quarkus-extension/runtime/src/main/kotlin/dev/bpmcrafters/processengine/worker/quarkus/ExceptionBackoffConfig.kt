package dev.bpmcrafters.processengine.worker.quarkus

import java.time.Duration

/** Shared by native augmentation (names only) and runtime resolution. */
object ExceptionBackoffConfig {
  const val PROPERTY = "dev.bpm-crafters.process-api.worker.backoff-exceptions"

  fun classNameOrNull(rawName: String): String? =
    rawName.removeSurrounding("[", "]").takeIf { it.isNotBlank() && '[' !in it && ']' !in it }
}

private const val BACKOFF_PROPERTY = ExceptionBackoffConfig.PROPERTY

internal fun resolveExceptionBackoffs(
  configured: Map<String, Duration>,
  loader: ClassLoader?
): Map<Class<out Throwable>, Duration> = buildMap {
  val rawNames = mutableMapOf<String, String>()
  for ((rawName, delay) in configured) {
    val name = exceptionClassName(rawName)
    require(!delay.isNegative) { "$BACKOFF_PROPERTY entry '$rawName' has negative delay $delay" }
    val previous = rawNames.putIfAbsent(name, rawName)
    require(previous == null) {
      "$BACKOFF_PROPERTY entries '$previous' and '$rawName' configure duplicate exception class '$name'"
    }
    put(loadExceptionClass(name, rawName, loader), delay)
  }
}

private fun exceptionClassName(rawName: String): String {
  return requireNotNull(ExceptionBackoffConfig.classNameOrNull(rawName)) {
    "$BACKOFF_PROPERTY entry '$rawName' must use a non-blank exception class name with at most one matched pair of brackets"
  }
}

private fun loadExceptionClass(name: String, rawName: String, loader: ClassLoader?): Class<out Throwable> = try {
  Class.forName(name, false, loader).asSubclass(Throwable::class.java)
} catch (failure: ClassNotFoundException) {
  throw IllegalArgumentException("$BACKOFF_PROPERTY entry '$rawName': class not found '$name'", failure)
} catch (failure: ClassCastException) {
  throw IllegalArgumentException("$BACKOFF_PROPERTY entry '$rawName': '$name' must extend java.lang.Throwable", failure)
} catch (failure: LinkageError) {
  throw IllegalArgumentException("$BACKOFF_PROPERTY entry '$rawName': cannot link class '$name'", failure)
}
