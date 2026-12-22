---
title: Process Engine Worker
---

Process Engine Worker is an independent component built on top of Process Engine API in order to accelerate the development of agnostic workers
for any process engine supported by Process Engine API. Its core runs without Spring; the Spring Boot starter and Quarkus extension add framework integration. It abstracts from specific worker clients and
API and allows to build universal workers.

## Framework-neutral registration

Add the core artifact instead of the Spring Boot starter:

```xml
<dependency>
  <groupId>dev.bpm-crafters.process-engine-worker</groupId>
  <artifactId>process-engine-worker-core</artifactId>
  <version>${process-engine-worker.version}</version>
</dependency>
```

Provide Process Engine API subscription and completion clients and a variable converter. This Java example
uses only core and Process Engine API types:

```java
import dev.bpmcrafters.processengine.worker.ProcessEngineWorker;
import dev.bpmcrafters.processengine.worker.Variable;
import dev.bpmcrafters.processengine.worker.registrar.ProcessEngineWorkerRegistrar;
import dev.bpmcrafters.processengine.worker.registrar.VariableConverter;
import dev.bpmcrafters.processengineapi.task.ServiceTaskCompletionApi;
import dev.bpmcrafters.processengineapi.task.TaskSubscriptionApi;
import java.util.Map;

public class PlainWorker {
  @ProcessEngineWorker("greet")
  public Map<String, Object> greet(@Variable("name") String name) {
    return Map.of("greeting", "Hello " + name);
  }

  public static void register(TaskSubscriptionApi subscriptions,
                              ServiceTaskCompletionApi completion,
                              VariableConverter converter) {
    var registrar = new ProcessEngineWorkerRegistrar(subscriptions, completion, converter);
    registrar.register(new PlainWorker());
  }
}
```

To register an explicit worker during application startup, add its participant to the Process Engine API lifecycle before the application starts:

```java
lifecycle.register(ProcessEngineWorkerRegistrar.registrationParticipant(new PlainWorker(), completion, converter));
```

The participant creates the registrar at `SUBSCRIPTION_REGISTRATION`, when the lifecycle provides the subscription API.
The application or its adapter drives the lifecycle.

## Spring Boot registration

First of all add the Process Engine Worker dependency to your projects classpath. In Maven add the following to your `pom.xml`:

```xml

<dependency>
  <groupId>dev.bpm-crafters.process-engine-worker</groupId>
  <artifactId>process-engine-worker-spring-boot-starter</artifactId>
  <version>${process-engine-worker.version}</version>
</dependency>
```

The application supplies Spring Boot, Spring Web or another source of a configured Jackson mapper, and
Spring's transaction module (`spring-tx`, also included by common data starters). Use the application's
Spring Boot BOM to align these dependencies. The worker uses the application's Jackson 3 mapper when
present and falls back to its Jackson 2 mapper. A custom `VariableConverter` can be supplied instead.

The starter includes the Process Engine API Spring Boot lifecycle bridge. It discovers annotated methods on
initialized Spring beans and registers them synchronously at `SUBSCRIPTION_REGISTRATION`. Lifecycle-aware
adapters start their initial pull and normal task delivery after this phase. Lazy workers initialized later register
as runtime subscriptions.

With the Camunda 7 Remote adapter 2026.11.2, use the `remote_scheduled` service task delivery strategy.
The `remote_subscribed` strategy in that release opens its client subscriptions during bean initialization,
before annotated workers register.

Now create a simple Spring component and annotate a method with a special annotation `@ProcessEngineWorker`:

```java

@Component
@RequiredArgsConstructor
public class MySmartWorker {

  private final FetchGoodsInPort fetchGoodsInPort;

  @ProcessEngineWorker(topic = "fetchGoods")
  public Map<String, Object> fetchGoods(
    @Variable(name = "order") Order order
  ) {
    // execute some business code
    var fetched = fetchGoodsInPort.fetchGoods(order);

    return Map.of("shipped", fetched);
  }
}
```

The `@ProcessEngineWorker` annotation supports the following properties:

| Property       | Type      | Default     | Description                                                                                                                                                                                                    |
|----------------|-----------|-------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `topic`        | `String`  | `"__unset"` | Topic name to subscribe this worker for. Alias for `value`.                                                                                                                                                    |
| `autoComplete` | `boolean` | `true`      | Flag indicating if the task should be automatically completed after the worker execution. If the return type is `Map<String, Any>`, it will overrule this setting and auto-complete with the returned payload. |
| `completion`   | `enum`    | `DEFAULT`   | Configures when the worker completes a task if `autoComplete` is active. Possible values are `DEFAULT`, `BEFORE_COMMIT`, and `AFTER_COMMIT`. Has no effect if the worker is not transactional.                 |
| `lockDuration` | `long`    | `-1`        | Optional lock duration in milliseconds for this worker. If set to `-1` (default), the global configuration of the process engine adapter will be used. (Available since `0.8.0`)                               |
| `tenantId`     | `String`  | `""`        | Optional tenant id to be used for current worker during the registration. Any non-blank value will be considered. If the value is empty, the value from the property will be used.                             |

### Spring merged-annotation compatibility

The worker resolves `@ProcessEngineWorker`'s `topic` and `value` as aliases, and resolves
`@Variable`'s `name` and `value` the same way. Existing worker declarations continue to work.

Spring's merged-annotation readers now expose each attribute separately. For example, Java shorthand
`@ProcessEngineWorker("orders")` and `@Variable("order")` set `value`. Reading `topic` or `name`
through `AnnotatedElementUtils.findMergedAnnotation` returns `__unset` or `__unnamed`, respectively.
Spring uses `@AliasFor` metadata to mirror those values, and the worker annotations now live in the
framework-neutral core.

To read the effective names, use the worker reflection helpers. In Kotlin, import `getTopic` and
`extractVariableName` from `dev.bpmcrafters.processengine.worker.registrar` and call
`method.getTopic()` and `parameter.extractVariableName()`. In Java, the Spring starter exposes
`ReflectionUtilsKt.getTopic(method)` and `ReflectionUtilsKt.extractVariableName(parameter)` in the
same package.

## Quarkus registration

First of all add the Process Engine Worker dependency to your projects classpath. In Maven add the following to your `pom.xml`:

```xml
<dependency>
  <groupId>dev.bpm-crafters.process-engine-worker</groupId>
  <artifactId>process-engine-worker-quarkus</artifactId>
  <version>${process-engine-worker.version}</version>
</dependency>
```

The extension discovers worker descriptors at build time and registers workers at runtime in the initial subscription phase.
It does not bundle an engine adapter. When the extension has workers to register and registration is enabled,
worker startup checks that CDI can resolve exactly one default-qualified `TaskSubscriptionApi` and one
default-qualified `ServiceTaskCompletionApi` (both in `dev.bpmcrafters.processengineapi.task`).

The extension includes the standalone
[Quarkus lifecycle bridge](https://github.com/bpm-crafters/process-engine-api-lifecycle-quarkus/blob/develop/docs/quarkus-bridge.md)
transitively. The bridge starts the lifecycle when CDI resolves an unqualified `TaskSubscriptionApi`.

Now annotate a method with a special annotation `@ProcessEngineWorker` to define a worker inside a `@ApplicationScoped` or `@Singleton` CDI bean:

```kotlin
import dev.bpmcrafters.processengine.worker.ProcessEngineWorker
import dev.bpmcrafters.processengine.worker.Variable
import jakarta.enterprise.context.ApplicationScoped

@ApplicationScoped
class GreetingWorker {
  @ProcessEngineWorker(topic = "greet")
  fun greet(@Variable(name = "name") name: String): Map<String, Any?> =
    mapOf("greeting" to "Hello $name")
}
```

The quarkus implementation supports the same properties as the spring-boot version.

## Method parameter resolution

Parameter resolution of the method annotated with `ProcessEngineWorker` is based on a set of strategies
registered by the `ParameterResolver` bean. Currently, the following parameters are resolved:

| Type                                  | Purpose                                                                  |
|---------------------------------------|--------------------------------------------------------------------------|
| TaskInformation                       | Helper abstracting all information about the external task.              |
| ExternTaskCompletionApi               | API for completing the external task manually                            |
| VariableConverter                     | Special utility to read the process variable map and deliver typed value | 
| Map<String, Object>                   | Payload object containing all variables.                                 |
| Type annotated with @Variable("name") | Marker for a process variable.                                           |

Usually, the requested variable is mandatory and the parameter resolver reports an error, if the requested variable is not
available in the process payload. If you want to inject the variable only if it exists in the payload you have two options.
Either you set the parameter `@Variable(name = "...", mandatory = false)` or you use `Optional<T>` instead of `T` as a variable
type. If you are using Kotlin and don't like `Optional`, make sure to declare variable type as nullable (`T?` instead of `T`) and
set the mandatory flag to `false`.

## Method return type

If the return type of the method is of type `Map<String, Object>` or compatible and the `autoComplete` flag is turned
on the annotation (defaults to `true`), the library will try to automatically complete the External Task
using the returned map as completion variables. If `autoComplete` is `true`, but no return value is provided, the task
will be completed without empty payload. This functionality is provided by the `ResultResolver` based on registered strategies.

## Throwing a BPMN Error

If you want to throw a BPMN error, please throw an instance of a `BPMNErrorOccured` exception from the method body. The exception
is a checked exception, in order to comply with Spring behavior of not rolling back transaction on checked exceptions.

## Transactional support

You can make a worker method transactional with a Spring or Jakarta EE `@Transactional` annotation on the method or the worker class.
The library recognizes the propagations `REQUIRED`, `REQUIRES_NEW`, `SUPPORTS` and `MANDATORY`.

By default, the library completes the task only after the transaction has committed.
If the completion then fails, your changes are already saved.
The engine delivers the task again, and the worker runs a second time.

To complete the task inside the transaction, set `completion = BEFORE_COMMIT` on `@ProcessEngineWorker`, or `completeTasksBeforeCommit: true` for all workers.
A failed completion then rolls back your changes.

This only works with an embedded engine, and only if:

* the engine uses the same transaction manager and data source as your application, and
* the adapter runs engine commands on the worker's thread. Its default executor uses `ForkJoinPool.commonPool()`. Replace it with this bean:

```kotlin
import dev.bpmcrafters.processengineapi.adapter.c7.embedded.shared.EngineCommandExecutor

@Bean
fun engineCommandExecutor() = EngineCommandExecutor { it.run() }
```

With a remote engine or Camunda 8, the completion can never be part of your transaction.
Keep the default and use the [idempotency registry](idempotency.md), so that a second delivery does not run the worker again.

## Custom Retries and Backoffs

Throw `dev.bpmcrafters.processengine.worker.FailJobException` to set the retry count and delay explicitly.
These values take precedence even if its cause matches a configured exception.

Configure `dev.bpm-crafters.process-api.worker.backoff-exceptions` to delay retries for specific exception classes.

In Quarkus `application.properties`, quote the fully qualified class name so the dots stay part of the map key:

```properties
dev.bpm-crafters.process-api.worker.backoff-exceptions."java.net.ConnectException"=PT10S
```

For `application.yml`, use the bracketed map key. To use YAML configuration in Quarkus, add the optional
`io.quarkus:quarkus-config-yaml` extension:

```yaml
dev:
  bpm-crafters:
    process-api:
      worker:
        backoff-exceptions:
          "[java.net.ConnectException]": PT10S
```

## Configuration

You can configure the Process Engine Worker by adding the following properties to your `application.properties` or `application.yml`:

```yaml
dev:
  bpm-crafters:
    process-api:
      worker:
        registerProcessWorkers: true # Enable or disable automatic worker registration
        completeTasksBeforeCommit: false # Determines whether tasks are completed before transaction commit
        tenantId: my-tenant # Specify the tenant ID for all workers, can be overridden by the value in the `@ProcessEngineWorker` annotation
        backoff-exceptions: # # Enables retries for specific exceptions. This can be used to prevent incidents, e.g. when a service is not reachable.
          "[java.net.ConnectException]": PT10S
```

Use for quarkus kebab-case configurations like, `tenant-id`, `complete-tasks-before-commit`, `register-process-workers`, ...
