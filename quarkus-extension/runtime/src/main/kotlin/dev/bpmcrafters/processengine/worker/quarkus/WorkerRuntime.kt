package dev.bpmcrafters.processengine.worker.quarkus

import dev.bpmcrafters.processengine.worker.idempotency.IdempotencyRegistry
import dev.bpmcrafters.processengine.worker.registrar.*
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.LifecycleActivation
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.LifecycleShutdownBarrier
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.LifecycleShutdownParticipant
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.TaskSubscriptionRegistrationEvent
import dev.bpmcrafters.processengineapi.task.ServiceTaskCompletionApi
import dev.bpmcrafters.processengineapi.task.TaskSubscriptionApi
import io.quarkus.arc.Arc
import io.quarkus.arc.InstanceHandle
import jakarta.enterprise.context.Dependent
import jakarta.enterprise.event.Observes
import jakarta.enterprise.inject.AmbiguousResolutionException
import jakarta.inject.Inject
import jakarta.inject.Singleton
import jakarta.transaction.TransactionManager
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.function.Supplier

@Singleton
class WorkerRuntime : LifecycleActivation, LifecycleShutdownParticipant {
  @Inject
  lateinit var config: WorkerConfig
  @Inject
  lateinit var transactions: TransactionManager
  private var descriptors = emptyList<WorkerDefinition>()
  private val handles = mutableListOf<InstanceHandle<*>>()
  private var subscriptions: SubscriptionTracker? = null
  @Volatile private var deliveries: DeliveryLifecycle? = null
  private val unsubscribeCallback = ThreadLocal<Boolean>()

  fun configure(descriptors: List<WorkerDefinition>) {
    this.descriptors = java.util.List.copyOf(descriptors)
  }

  override fun requiresLifecycle(): Boolean = config.enabled() && config.registerProcessWorkers() && descriptors.isNotEmpty()

  override fun validateRequiredClients() {
    requiredSupplier(TaskSubscriptionApi::class.java)
    requiredSupplier(ServiceTaskCompletionApi::class.java)
  }

  fun registerSubscriptions(@Observes event: TaskSubscriptionRegistrationEvent) {
    if (!requiresLifecycle()) return
    try {
      val lifecycle = DeliveryLifecycle(Arc.container().executorService)
      deliveries = lifecycle
      subscriptions = SubscriptionTracker(event.getTaskSubscriptionApi(), lifecycle, unsubscribeExecutor())
      val registrar = registrar()
      descriptors.forEach { register(registrar, it) }
    } catch (failure: Exception) {
      throw IllegalStateException("Failed to start process engine workers", failure)
    }
  }

  private fun registrar() = ProcessEngineWorkerRegistrar(
    WorkerRuntimeOptions(
      completeTasksBeforeCommit = config.completeTasksBeforeCommit(),
      removeTaskResultOnCompletion = config.removeTaskResultOnCompletion(),
      tenantId = config.tenantId().orElse(null),
      backoffExceptions = resolveExceptionBackoffs(config.backoffExceptions(), Thread.currentThread().contextClassLoader)
    ),
    checkNotNull(subscriptions), required(ServiceTaskCompletionApi::class.java), required(VariableConverter::class.java),
    required(ParameterResolver::class.java), required(ResultResolver::class.java), JtaWorkerTransactionExecutor(transactions),
    required(ProcessEngineWorkerMetrics::class.java), required(IdempotencyRegistry::class.java)
  )

  private fun register(registrar: ProcessEngineWorkerRegistrar, definition: WorkerDefinition) {
    val beanClass = Class.forName(definition.beanClass(), false, Thread.currentThread().contextClassLoader)
    val method = WorkerMethods.resolve(beanClass, definition.methodDescriptor())
    val metadata = method.workerMetadata(beanClass)
    val worker = worker(definition.beanIdentifier())
    require(method.canAccess(worker) || method.trySetAccessible()) { "Cannot access managed worker method $method" }
    val coordinator = CdiDeliveryCoordinator(definition, method, transactions, checkNotNull(deliveries))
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

  override fun beginShutdown(): LifecycleShutdownBarrier {
    val owned = handles.toList()
    handles.clear()
    val lifecycle = deliveries
    val drained = subscriptions?.closeAsync() ?: lifecycle?.closeAsync() ?: CompletableFuture.completedFuture<Void>(null)
    return LifecycleShutdownBarrier(
      drained,
      lifecycle?.resourcesReleased() ?: CompletableFuture.completedFuture<Void>(null)
    ) { destroy(owned) }
  }

  override fun isShutdownCallback(): Boolean = deliveries?.inDelivery() == true || unsubscribeCallback.get() == true

  override fun ownsPendingShutdownTransaction(): Boolean =
    transactions.transaction?.let { deliveries?.retains(it) } == true

  private fun unsubscribeExecutor(): Executor {
    val applicationClassLoader = Thread.currentThread().contextClassLoader
    return Executor { action ->
      val callback = Runnable {
        unsubscribeCallback.set(true)
        try {
          action.run()
        } finally {
          unsubscribeCallback.remove()
        }
      }
      // Callers may synchronously stop from the only thread in Arc's executor.
      Thread(null, callback, "process-engine-worker-unsubscribe", 0, false).apply {
        isDaemon = true
        contextClassLoader = applicationClassLoader
      }.start()
    }
  }

  private fun own(handle: InstanceHandle<*>) {
    if (handle.bean?.scope == Dependent::class.java) handles.add(handle)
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
}
