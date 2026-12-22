# Process Engine API Worker


[![stable](https://img.shields.io/badge/lifecycle-STABLE-green.svg)](https://github.com/holisticon#open-source-lifecycle)
[![Development branches](https://github.com/bpm-crafters/process-engine-worker/actions/workflows/development.yml/badge.svg)](https://github.com/bpm-crafters/process-engine-worker/actions/workflows/development.yml)
[![Maven Central Version](https://img.shields.io/maven-central/v/dev.bpm-crafters.process-engine-worker/process-engine-worker-spring-boot-starter)](https://central.sonatype.com/artifact/dev.bpm-crafters.process-engine-worker/process-engine-worker-spring-boot-starter)


## Purpose of the library

A small, annotation-based worker library for external tasks using Process Engine API.
Use framework-neutral core, the Spring Boot starter, or the Quarkus extension.

## How to use with Spring Boot

Add the following dependency to your project's class path:

```xml
<dependency>
  <groupId>dev.bpm-crafters.process-engine-worker</groupId>
  <artifactId>process-engine-worker-spring-boot-starter</artifactId>
</dependency>
```

For variable conversion, the Spring Boot starter uses the application's Jackson 3 `ObjectMapper` bean when present.
Otherwise it uses the Jackson 2 `ObjectMapper` bean. A custom `VariableConverter` bean overrides both defaults.

For programmatic method discovery in Kotlin, the starter's `getAnnotatedWorkers()` extension inspects the
target class of a Spring proxy. The core module's `getAnnotatedWorkerMethods()` extension inspects the
object's runtime class.

If you read worker or variable names through Spring's merged-annotation API, see the
[annotation compatibility notes](docs/process-engine-worker.md#spring-merged-annotation-compatibility).

The simplest way to implement the worker is to provide a component, with a worker method receiving typed
objects and returning a map of variables, which are automatically published as process variables.

```java
@Component
@RequiredArgsConstructor
public class MySmartWorker {

  private final FetchGoodsInPort fetchGoodsInPort;

  @ProcessEngineWorker("fetchGoods")
  public Map<String, Object> fetchGoods(
    @Variable(name = "order") Order order
  ) {
    // execute some business code
    var fetched = fetchGoodsInPort.fetchGoods(order);
    
    return Map.of("shipped", fetched);
  }
}

```

If you need more control in your worker, you can supply more parameters in your worker method, including the
`ExternalTaskCompletionApi` and invoke it manually:

```java 

@Component
@RequiredArgsConstructor
public class MyWorker {
  
  private final FetchGoodsInPort fetchGoodsInPort;
  
  @ProcessEngineWorker(topic = "fetchGoods", autoComplete = false)
  public void fetchGoods(
    TaskInformation taskInformation,
    ExternalTaskCompletionApi externalTaskCompletionApi,
    VariableConverter variableConverter,
    Map<String, Object> processPayload
  ) {
    var order = variableConverter.mapToType(payload.get("order"), Order.class);

    // execute some business code
    var fetched = fetchGoodsInPort.fetchGoods(order);

    // complete the task using process engine API
    externalTaskCompletionApi.completeTask(
      new CompleteTaskCmd(taskInformation.getTaskId(), () -> Map.of("shipped", fetched))
    ).get();
  }
}
```

Parameter resolution of the method annotated with `ProcessEngineWorker` is based on a set of strategies
registered by the `ParameterResolver` bean. Currently, the following parameters are resolved:

| Type                                     | Purpose                                                                   |
|------------------------------------------|---------------------------------------------------------------------------|
| TaskInformation                          | Helper abstracting all information about the external task.               |
| ExternTaskCompletionApi                  | API for completing the external task manually                             |
| VariableConverter                        | Special utility to read the process variable map and deliver typed value  | 
| Map<String, Object>                      | Payload object containing all variables.                                  |
| Type annotated with `@Variable("name")`  | Marker for a process variable.                                            |

Usually, the requested variable is mandatory and the parameter resolver reports an error, if the requested variable is not 
available in the process payload. If you want to inject the variable only if it exists in the payload you have two options.
Either you set the parameter `@Variable(name = "...", mandatory = false)` or you use `Optional<T>` instead of `T` as a variable
type. If you are using Kotlin and don't like `Optional`, make sure to declare variable type as nullable (`T?` instead of `T`) and 
set the mandatory flag to `false`. 

If the return type of the method is of type `Map<String, Object>` or compatible and the `autoComplete` flag is turned
on the annotation is `true` (defaults to `true`), the library will try to automatically complete the External Task 
using the returned map as completion variables. If `autoComplete` is `true`, but no return value is provided, the task
will be completed without empty payload. This functionality is provided by the `ResultResolver` based on registered strategies.

If you want to throw a BPMN error, please throw an instance of a `BPMNErrorOccured`.

## How to use with Quarkus

The extension requires Java 21 or later and Quarkus 3.37.3 or later.

Add the quarkus extension to your project:

```xml
<dependency>
  <groupId>dev.bpm-crafters.process-engine-worker</groupId>
  <artifactId>process-engine-worker-quarkus</artifactId>
  <version>${process-engine-worker.version}</version>
</dependency>
```

The extension does not bundle an engine adapter. Your application or adapter must
provide exactly one default-qualified CDI bean of each type: `TaskSubscriptionApi`
and `ServiceTaskCompletionApi` (both in `dev.bpmcrafters.processengineapi.task`) for
active worker registration. The extension includes the standalone
[Quarkus lifecycle bridge](https://github.com/bpm-crafters/process-engine-api-lifecycle-quarkus/blob/develop/docs/quarkus-bridge.md)
transitively. The bridge starts the lifecycle when CDI resolves an unqualified
`TaskSubscriptionApi`, even without worker registration. It has no enable flag.

Implement a worker:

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

For more details, see [Quarkus worker registration](docs/process-engine-worker.md#quarkus-registration) and the
[Quarkus example](examples/quarkus-order-fullfillment/README.md).

## Customizations

You might want to register your own parameter resolution strategies. For this purpose, please construct 
the parameter resolver bean on your own and register your own strategies. Your custom strategy must implement
`ParameterResolutionStrategy` interface:

```kotlin

@Configuration
class MyConfig {

  @Bean
  fun myParameterResolver(): ParameterResolver {
    return ParameterResolver.builder().addStrategy(
      MyCustomParameterResolutionStrategy(),
    ).build()
  }
}

```

Optionally, you might want to register own result resolution strategies. For this purpose, please construct
the result resolver bean on your own and register your own strategies:

```kotlin

@Configuration
class MyConfig {

  @Bean
  fun myResultResolver(): ResultResolver {
    return ResultResolver.builder().addStrategy(
      ResultResolutionStrategy(
        resultMatcher = { method -> ... },
        resultConverter = { result -> ... },
      ),
    ).build()
  }
}

```

To disable the worker runtime, for example in an integration test, set
`dev.bpm-crafters.process-api.worker.enabled=false`.
In Quarkus, this does not disable [startup resource deployment](docs/process-deployment.md#quarkus)
or stop the bridge from starting the lifecycle when a default `TaskSubscriptionApi` is available.

## Examples

Build and run the examples with JDK 21. Run `./mvnw --version` from the repository root to check which JDK Maven uses.

The two Spring Boot order-fulfillment examples use the code in `examples/order-fulfillment-common` as a Maven
dependency. Each application directory contains its own launcher, engine configuration and BPMN resources.
The HTTP request scripts shared by both applications are in `examples/order-fulfillment-common`.

### Spring Boot 3 with Camunda 7 embedded

```sh
./mvnw -DskipITests -pl examples/order-fulfillment-spb3 -am package
java -jar examples/order-fulfillment-spb3/target/*-spb3-*.jar --spring.profiles.active=c7embedded
```

### Spring Boot 4 with self-managed Camunda 8.9

Camunda stores orchestration data in a file-based H2 database inside the Compose stack.

```sh
./mvnw -DskipITests -pl examples/order-fulfillment-spb4 -am package
docker compose --project-directory examples/order-fulfillment-spb4 up -d --wait
java -jar examples/order-fulfillment-spb4/target/*-spb4-*.jar --spring.profiles.active=c8sm
```

The Operate / Tasklist UI is available at http://localhost:8088 (login `demo` / `demo`).
The application's own REST API / OpenAPI UI runs on http://localhost:8080 — this is why
the orchestration container is published on `8088` rather than `8080`.

With the Compose services running, the worker smoke test starts its own application instance,
runs a Camunda process to completion, and checks the payment, inventory, and shipping worker outputs.

```sh
./mvnw -DskipITests -pl examples/order-fulfillment-spb4 -am test \
  -DorderFulfillmentSmokeTest=true -Dtest=OrderFulfillmentWorkerTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

### Spring Boot 4 with Camunda SaaS

Run the Spring Boot 4 jar with the `c8cloud` profile and set the following environment variables.

```properties
ZEEBE_REGION=..
ZEEBE_CLUSTER_ID=..
ZEEBE_CLIENT_ID=..
ZEEBE_CLIENT_SECRET=...
```

After starting application, you can either use Open API endpoints or just run the
HTTP client tests using your IntelliJ, located in the example directory.

Don't forget to first deploy the process! 
Either manually via operate / modeler, or with the HTTP client script: 
c8-deploy-process.http
