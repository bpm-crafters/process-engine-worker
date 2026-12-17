# Quarkus order fulfillment Example

A simple example application demonstrating process-engine-worker setup within a quarkus application.
The example uses Camunda 8.8 and requires Java 21 or later and Quarkus 3.37.3 or later.

## Getting Started

Prerequisites: JDK 21 or later, Docker with Compose, and enough memory for Camunda and Elasticsearch (allow at least 4 GB for Docker).

**Start the docker compose stack from this directory**

```shell
docker compose up -d
```

**Build and run the quarkus app**

From the repository root:

```shell
./mvnw -B -ntp -pl quarkus-extension/deployment,examples/quarkus-order-fullfillment -am clean install -DskipITests
java -jar examples/quarkus-order-fullfillment/target/quarkus-app/quarkus-run.jar
```

**Links**

- Operate: [http://localhost:8088/operate](http://localhost:8088/operate)
  - Login with demo demo
- Example App: [http://localhost:8080](http://localhost:8080)

## Startup and offline tests

The worker extension brings in the standalone [Quarkus lifecycle bridge](https://github.com/bpm-crafters/process-engine-api-lifecycle-quarkus/blob/develop/docs/quarkus-bridge.md). The bridge starts automatically when CDI can resolve an unqualified `TaskSubscriptionApi`. The worker setting controls worker registration, not the bridge. The example starts Camunda delivery after startup deployment and subscription registration. At shutdown, it stops notification refresh, removes subscriptions, and drains active callbacks before closing its service-task and notification clients.

If startup fails during a lifecycle phase, the example closes both clients during CDI teardown, after the worker finishes unsubscribing.

The [POM](pom.xml) pins the Camunda 8.8 adapter (`2026.09.1`) separately from the Spring Boot example and aligns `process-engine-api` and `process-engine-api-impl` to `1.8`. The adapter was built against 1.7, so the example uses [local compatibility code](src/main/java/dev/bpmcrafters/example/quarkus/configuration/C8SubscriptionCompatibility.java) for registration and restriction validation on 1.8. Delivery still uses the pinned adapter and SDK, and the compatibility class delegates unsubscription and metadata to the adapter.

The default test profile runs without a Camunda connection. It hides the example's `TaskSubscriptionApi` from CDI programmatic lookup, so the bridge has no API to start with. It also disables worker registration and startup deployment and replaces engine calls from REST endpoints with test doubles:

```properties
dev.bpm-crafters.process-api.worker.enabled=false
dev.bpm-crafters.process-api.worker.deployment.enabled=false
example.camunda.startup-enabled=false
```

The lifecycle tests opt back into startup and use fake Camunda clients to test registration, shutdown, and startup rollback without an engine.

## Example szenarios

Use [order-fulfillment.http](order-fulfillment.http) in an HTTP client.

- Happy Path: Receive Order and fulfill order
- Error Path: Payment failed and order canceled
- Order Delayed: Inform customer on delay and order is fulfilled
