package dev.bpmcrafters.processengine.worker.quarkus

import dev.bpmcrafters.processengine.worker.idempotency.IdempotencyRegistry
import dev.bpmcrafters.processengine.worker.registrar.*
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycleContext
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycleParticipant
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.TaskSubscriptionRegistrationEvent
import dev.bpmcrafters.processengineapi.task.ServiceTaskCompletionApi
import dev.bpmcrafters.processengineapi.task.TaskSubscriptionApi
import io.quarkus.arc.Arc
import io.quarkus.arc.InstanceHandle
import io.quarkus.runtime.ShutdownEvent
import io.quarkus.runtime.StartupEvent
import jakarta.annotation.Priority
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.context.BeforeDestroyed
import jakarta.enterprise.context.Dependent
import jakarta.enterprise.event.Observes
import jakarta.enterprise.event.Reception.IF_EXISTS
import jakarta.enterprise.inject.AmbiguousResolutionException
import jakarta.inject.Inject
import jakarta.inject.Singleton
import jakarta.interceptor.Interceptor
import jakarta.transaction.TransactionManager
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Executor
import java.util.function.Supplier

@Singleton
class WorkerRuntime : ProcessApplicationLifecycleParticipant {
  @Inject
  lateinit var config: WorkerConfig
  @Inject
  lateinit var transactions: TransactionManager
  private var descriptors = emptyList<WorkerDefinition>()
  @Volatile private var registration: Registration? = null
  private var registered = false
  @Volatile private var shutdown: Shutdown? = null
  private val workerCallback = ThreadLocal<Boolean>()

  private class Registration(api: TaskSubscriptionApi, val dispatcher: Executor) {
    val deliveries = DeliveryLifecycle(Arc.container().executorService)
    val subscriptions = SubscriptionTracker(api, deliveries, dispatcher)
    val handles = mutableListOf<InstanceHandle<*>>()
    val registrationSettled = CompletableFuture<Void>()
  }

  private data class Shutdown(val drained: CompletableFuture<Void>, val finished: CompletableFuture<Void>)

  fun configure(descriptors: List<WorkerDefinition>) {
    this.descriptors = java.util.List.copyOf(descriptors)
  }

  private fun registrationEnabled(): Boolean = config.enabled() && config.registerProcessWorkers() && descriptors.isNotEmpty()

  // The standalone bridge starts after default-priority startup observers.
  fun validateRequiredClients(@Observes event: StartupEvent) {
    if (!registrationEnabled()) return
    requiredSupplier(TaskSubscriptionApi::class.java)
    requiredSupplier(ServiceTaskCompletionApi::class.java)
  }

  fun verifyRegistration(@Observes @Priority(Int.MAX_VALUE) event: StartupEvent) {
    check(!registrationEnabled() || registered) {
      "The process application lifecycle did not reach worker registration"
    }
  }

  fun registerSubscriptions(@Observes event: TaskSubscriptionRegistrationEvent) {
    if (!registrationEnabled()) return
    val current = synchronized(this) {
      check(registration == null) { "Process engine workers have already registered" }
      Registration(event.context.getTaskSubscriptionApi(), shutdownExecutor()).also { registration = it }
    }
    workerCallback.set(true)
    try {
      val registrar = registrar()
      descriptors.forEach {
        checkRegistrationOpen()
        register(registrar, it)
      }
      synchronized(this) {
        checkRegistrationOpen()
        registered = true
      }
    } catch (failure: Exception) {
      throw IllegalStateException("Failed to start process engine workers", failure)
    } finally {
      workerCallback.remove()
      current.registrationSettled.complete(null)
    }
  }

  private fun currentRegistration() = checkNotNull(registration)

  private fun checkRegistrationOpen() {
    check(shutdown == null) { "shutdown was requested during worker registration" }
  }

  private fun registrar() = ProcessEngineWorkerRegistrar(
    WorkerRuntimeOptions(
      completeTasksBeforeCommit = config.completeTasksBeforeCommit(),
      removeTaskResultOnCompletion = config.removeTaskResultOnCompletion(),
      tenantId = config.tenantId().orElse(null),
      backoffExceptions = resolveExceptionBackoffs(config.backoffExceptions(), Thread.currentThread().contextClassLoader)
    ),
    currentRegistration().subscriptions, required(ServiceTaskCompletionApi::class.java), required(VariableConverter::class.java),
    required(ParameterResolver::class.java), required(ResultResolver::class.java), JtaWorkerTransactionExecutor(transactions),
    required(ProcessEngineWorkerMetrics::class.java), required(IdempotencyRegistry::class.java)
  )

  private fun register(registrar: ProcessEngineWorkerRegistrar, definition: WorkerDefinition) {
    val beanClass = Class.forName(definition.beanClass(), false, Thread.currentThread().contextClassLoader)
    val method = WorkerMethods.resolve(beanClass, definition.methodDescriptor())
    val metadata = method.workerMetadata(beanClass)
    val worker = worker(definition.beanIdentifier())
    require(method.canAccess(worker) || method.trySetAccessible()) { "Cannot access managed worker method $method" }
    val coordinator = CdiDeliveryCoordinator(definition, method, transactions, currentRegistration().deliveries)
    checkRegistrationOpen()
    registrar.register(method, checkNotNull(metadata), coordinator) { arguments ->
      coordinator.invokeReference { method.invoke(worker, *arguments) }
    }
  }

  private fun worker(identifier: String): Any {
    val bean = Arc.container().bean<Any>(identifier)
      ?: error("Discovered worker CDI bean is unavailable: $identifier")
    val handle = Arc.container().instance(bean)
    check(handle.isAvailable) { "Discovered worker CDI bean is unavailable: $identifier" }
    own(handle)
    return handle.get()
  }

  private fun <T> required(type: Class<T>): T {
    val handle = requiredSupplier(type).get()
    own(handle)
    return handle.get()
  }

  private fun <T> requiredSupplier(type: Class<T>): Supplier<InstanceHandle<T>> {
    val message = "Active process engine workers require exactly one CDI bean of type ${type.name}"
    val supplier = try {
      Arc.container().beanInstanceSupplier(type)
    } catch (failure: AmbiguousResolutionException) {
      throw IllegalStateException(message, failure)
    }
    return checkNotNull(supplier) { message }
  }

  override fun getPhase() = ProcessApplicationPhase.STOPPING

  override fun onPhase(context: ProcessApplicationLifecycleContext) {
    // Portable dispatch holds the coordinator monitor. An in-flight worker or adapter
    // callback may need it, so rollback and programmatic stop can only initiate drain here.
    beginShutdown(context.getStartupFailure())
  }

  // Quarkus shutdown needs a drain boundary before the bridge dispatches STOPPED.
  fun shutdown(@Observes @Priority(SHUTDOWN_PRIORITY) event: ShutdownEvent) = awaitOrLog()

  // A later startup observer can fail after the bridge reached RUNNING but before Quarkus
  // installs ShutdownEvent dispatch. Drain before the bridge stops that lifecycle in CDI teardown.
  fun beforeDestroy(
    @Observes(notifyObserver = IF_EXISTS) @BeforeDestroyed(ApplicationScoped::class) @Priority(SHUTDOWN_PRIORITY) event: Any
  ) = awaitOrLog()

  private fun awaitOrLog() {
    try {
      shutdownWorkers()
    } catch (failure: Throwable) {
      LOGGER.log(System.Logger.Level.ERROR, "Process engine worker shutdown failed", failure)
    }
  }

  /** Stops only worker resources; lifecycle transitions belong to the bridge or application. */
  fun shutdownWorkers() {
    val current = registration ?: return
    val stopping = beginShutdown() ?: return
    if (workerCallback.get() == true || current.deliveries.inDelivery()) return
    try {
      // An ambient transaction can still hold a worker reference after deliveries drain.
      // Return to its owner so it can finish; everyone else waits for complete cleanup.
      if (transactions.transaction?.let(current.deliveries::retains) == true) stopping.drained.join()
      else stopping.finished.join()
    } catch (failure: CompletionException) {
      throw failure.cause ?: failure
    }
  }

  private fun beginShutdown(startupFailure: Throwable? = null): Shutdown? {
    val launch = CompletableFuture<Void>()
    val (current, stopping) = synchronized(this) {
      shutdown?.let { return it }
      val current = registration ?: return null
      // Let the registrar receive any in-flight handle before the tracker starts unsubscribing.
      val drained = launch.thenCompose { current.registrationSettled }.thenCompose { current.subscriptions.closeAsync() }
      val finished = CompletableFuture.allOf(drained, current.deliveries.resourcesReleased())
        .handleAsync<Void>({ _, failure ->
          release(current, failure, startupFailure)
          null
        }, current.dispatcher)
      current to Shutdown(drained, finished).also { shutdown = it }
    }
    try {
      // Stop admitting deliveries now; launch tracker cleanup outside the runtime lock.
      current.deliveries.closeAsync()
    } finally {
      launch.complete(null)
    }
    return stopping
  }

  private fun release(current: Registration, drainFailure: Throwable?, startupFailure: Throwable?) {
    val failure = (drainFailure as? CompletionException)?.cause ?: drainFailure
    val disposalFailure = runCatching { destroy(current.handles) }.exceptionOrNull()
    current.handles.clear()
    if (failure != null && disposalFailure != null && disposalFailure !== failure) failure.addSuppressed(disposalFailure)
    val problem = failure ?: disposalFailure ?: return
    if (startupFailure != null && startupFailure !== problem) startupFailure.addSuppressed(problem)
    throw problem
  }

  private fun shutdownExecutor(): Executor {
    val applicationClassLoader = Thread.currentThread().contextClassLoader
    return Executor { action ->
      val callback = Runnable {
        workerCallback.set(true)
        try {
          action.run()
        } finally {
          workerCallback.remove()
        }
      }
      // Neither unsubscribe nor dependent disposal can rely on an Arc executor thread.
      Thread(null, callback, "process-engine-worker-shutdown", 0, false).apply {
        isDaemon = true
        contextClassLoader = applicationClassLoader
      }.start()
    }
  }

  private fun own(handle: InstanceHandle<*>) {
    if (handle.bean?.scope == Dependent::class.java) currentRegistration().handles.add(handle)
  }

  private fun destroy(owned: List<InstanceHandle<*>>) {
    var problem: Throwable? = null
    owned.asReversed().forEach { handle ->
      try {
        handle.destroy()
      } catch (destructionFailure: Throwable) {
        val previous = problem
        if (previous == null) problem = destructionFailure
        else if (previous !== destructionFailure) previous.addSuppressed(destructionFailure)
      }
    }
    problem?.let { throw it }
  }

  companion object {
    private const val SHUTDOWN_PRIORITY = Interceptor.Priority.APPLICATION - 1
    private val LOGGER = System.getLogger(WorkerRuntime::class.java.name)
  }
}
