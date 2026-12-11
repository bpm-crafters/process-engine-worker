package dev.bpmcrafters.processengineapi.quarkus.lifecycle

import dev.bpmcrafters.processengineapi.impl.lifecycle.DefaultProcessApplicationLifecycle
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycle
import io.quarkus.arc.DefaultBean
import jakarta.enterprise.inject.Produces
import jakarta.inject.Singleton

@Singleton
class LifecycleBeans {
  @Produces
  @Singleton
  @DefaultBean
  fun lifecycle(): ProcessApplicationLifecycle = DefaultProcessApplicationLifecycle()
}
