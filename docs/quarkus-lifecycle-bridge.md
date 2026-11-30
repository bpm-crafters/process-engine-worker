---
title: Quarkus Lifecycle Bridge
---

Use the lifecycle bridge to coordinate process application startup and shutdown. Register initial subscriptions before starting delivery, and stop admitting work before releasing resources. The bridge runs at application runtime, not during Quarkus build-time augmentation.

## Add and configure the bridge

`process-engine-worker-quarkus` already includes the bridge. To use lifecycle events without the worker extension, add the runtime artifact directly. It does not depend on the worker or Spring.

```xml
<dependency>
  <groupId>dev.bpm-crafters.process-engine-worker</groupId>
  <artifactId>process-engine-api-lifecycle-quarkus</artifactId>
  <version>${process-engine-worker.version}</version>
</dependency>
```

If you use an older adapter, check that Maven resolves both `process-engine-api` and `process-engine-api-impl` to `1.8`, as shown in the [example POM](../examples/quarkus-order-fullfillment/pom.xml). Version alignment does not make a binary-incompatible adapter work. Verify that your adapter supports 1.8, including task registration and unsubscription at runtime. See the [Quarkus example](../examples/quarkus-order-fullfillment/README.md#startup-and-offline-tests) for a workaround specific to its pinned Camunda 8 adapter.

The bridge does not supply an engine adapter or create a fallback API. Standalone automatic startup looks up an `@Default` `TaskSubscriptionApi` lazily. It skips startup if no such bean exists and reports an error if the lookup is ambiguous.

With the worker extension installed, the default (unset) mode does not start the lifecycle when workers are disabled, no worker descriptors were discovered, or automatic worker registration is disabled. This avoids creating a subscription client just because its CDI producer is available.

Set `dev.bpm-crafters.process-api.lifecycle.enabled=true` to opt in independently of worker registration, or `false` to opt out. Opting in still needs a default subscription API to start the lifecycle. Do not disable the lifecycle while expecting discovered workers to register automatically: the extension reports that configuration rather than silently leaving workers unregistered. To run without worker registration, disable workers or set `dev.bpm-crafters.process-api.worker.register-process-workers=false`.

If automatic startup is skipped or disabled, the driver does not install its CDI-discovered participants or event publishers. Manually transitioning the portable coordinator in that case does not publish the bridge's CDI lifecycle events.

## Observe lifecycle phases

The events in `dev.bpmcrafters.processengineapi.quarkus.lifecycle` mirror the [Spring Boot bridge](https://github.com/bpm-crafters/process-engine-api-lifecycle-springboot/blob/develop/docs/spring-boot-bridge.md). They expose the named boundaries of the [portable Process Engine API lifecycle](https://github.com/bpm-crafters/process-engine-api/blob/1.8/docs/lifecycle.md). Observe a specific event or observe `ProcessEngineApiLifecycleEvent` and read `getPhase()` to handle the named events together.

| `ProcessApplicationPhase` | Integer value | Quarkus event | Use this boundary to |
| --- | ---: | --- | --- |
| `INFRASTRUCTURE_READY` | `Integer.MIN_VALUE + 1000` | `ProcessApplicationInfrastructureReadyEvent` | Prepare or validate infrastructure. |
| `SUBSCRIPTION_REGISTRATION` | `Integer.MIN_VALUE + 10000` | `TaskSubscriptionRegistrationEvent` | Register initial task subscriptions with `getTaskSubscriptionApi()`. |
| `SUBSCRIPTIONS_REGISTERED` | `Integer.MIN_VALUE + 20000` | `TaskSubscriptionsRegisteredEvent` | Run work that requires all initial subscriptions to exist. |
| `RUNNING` | `42` | `ProcessApplicationRunningEvent` | Start normal delivery. |
| `STOPPING` | `Integer.MAX_VALUE - 1000` | `ProcessApplicationStoppingEvent` | Stop admitting new engine work. |
| `STOPPED` | `Integer.MAX_VALUE` | `ProcessApplicationStoppedEvent` | Close application-owned engine clients that deliveries no longer need. |

`NOT_STARTED` (`Integer.MIN_VALUE`) is the initial state, not an event.

Use synchronous CDI observers (`@Observes`, not `@ObservesAsync`). Finish initial registration before the observer returns. Use the exact client from `TaskSubscriptionRegistrationEvent.getTaskSubscriptionApi()`; do not look up a second CDI client. Dynamic subscriptions can still use `TaskSubscriptionApi` during normal runtime. They do not belong to the initial registration window.

This simplified observer shows how to register with the event's client and retain that same client and the handle for unsubscription. The [order fulfillment application](../examples/quarkus-order-fullfillment/src/main/java/dev/bpmcrafters/example/quarkus/configuration/CamundaDeliveryLifecycle.java) also wraps notification delivery and termination callbacks in an admission gate so it can drain them at shutdown.

```java
public void register(@Observes TaskSubscriptionRegistrationEvent event) {
  if (!enabled) return;
  final TaskSubscriptionApi api = event.getTaskSubscriptionApi();
  registration = new Registration(api, api.subscribeForTask(intake.command()).join());
}
```

Wait only for the registration acknowledgment, not for a task to be delivered or for work that needs the lifecycle transition to finish. The example starts delivery separately at `RUNNING`.

Use CDI observers for synchronous work at a named phase. For precise ordering, declare a portable `ProcessApplicationLifecycleParticipant` as a CDI bean with a custom integer phase. For example, `SUBSCRIPTIONS_REGISTERED + 10` runs after initial registration and before `RUNNING`. The bridge supplies a Quarkus `@DefaultBean` for `ProcessApplicationLifecycle`; supply your own default-qualified CDI bean to replace it. With the default coordinator, portable shutdown participants are attempted even if another participant fails. A thrown exception in one CDI observer can prevent later observers of the same event from running; observer priorities do not make that cleanup safe.

Worker descriptor discovery stays at augmentation. At runtime, the worker extension registers the discovered workers with the exact client supplied by the registration context. When enabled, startup resource deployment completes before normal delivery begins. For a deployment-only application, see [Quarkus process deployment](process-deployment.md#quarkus); it does not require a task subscription or completion client.

## Drive startup and shutdown

Quarkus normally drives the bridge. To drive it from application code, use `startLifecycle()` and `stopLifecycle()` on `QuarkusProcessApplicationLifecycleDriver`. Starting an already running driver has no effect; you cannot restart the same instance after shutdown or failed startup. A custom coordinator must reach at least `RUNNING` and remain below `STOPPING` for startup to succeed. If startup fails, the driver rolls back and preserves the startup exception. It attaches rollback failures as suppressed exceptions, even if cleanup fails after the driver has thrown the startup exception.

When using the automatic bridge, call the public driver's `stopLifecycle()` to begin and coordinate shutdown. Do not transition the portable coordinator directly to `STOPPING` or `STOPPED`: that bypasses the driver's coordination of worker admission and shutdown barriers and can run final cleanup before active work has drained.

## Coordinate asynchronous shutdown

Implement `LifecycleShutdownParticipant` as a CDI bean when a consumer can still use engine resources after admission closes. Use this SPI to make shutdown wait for that work, rather than blocking a CDI observer or portable phase participant. Both SPI types are in `dev.bpmcrafters.processengineapi.quarkus.lifecycle`.

In `beginShutdown()`, close admission and initiate shutdown during `STOPPING`. Return a `LifecycleShutdownBarrier` without waiting. Its stages and callback serve different purposes:

| Barrier member | What to provide |
| --- | --- |
| `drained` | A stage that settles after active calls and asynchronous unsubscribe finish. If unsubscribe fails, still drain active work before failing the stage. |
| `transactionsReleased` | A stage that settles when caller-owned transaction synchronizations no longer need retained resources. Use an already-completed stage if there are none. |
| `cleanup` | A callback that releases resources retained by this participant after both stages settle, even if a stage failed. Use a no-op if there is nothing to release here. |

Implement the caller probes without blocking:

- Return `true` from `isShutdownCallback()` when the current callback must return before shutdown can progress. The driver does not wait from that callback.
- Override `ownsPendingShutdownTransaction()` if your integration retains resources for caller-owned transactions. Return `true` only when the current thread owns a pending transaction for which your integration still retains resources. The driver uses this probe only during container teardown. The JVM default returns `false`; integrations with no retained transactions can leave it unchanged.

If either probe throws, the driver reports the failure and continues shutdown without waiting on that caller. The order fulfillment application marks refresh, notification delivery, and termination callbacks. Its `drained` stage covers admitted callbacks, refresh shutdown, and unsubscription. It returns a completed `transactionsReleased` stage because it retains no caller-owned transactions.

The driver waits outside the portable coordinator monitor. Unless the caller must return before shutdown can progress:

- **Programmatic `stopLifecycle()`** waits for all `drained` stages. It then checks the transaction-release stages and waits for finalization only if they have all settled. Otherwise, it can return before `STOPPED`, even if the pending transaction belongs to another thread.
- **Quarkus `ShutdownEvent`** waits for finalization, including transaction releases, before returning so Arc is still available during final cleanup. If the teardown caller owns a retained transaction, the driver uses the same wait as a programmatic stop so the caller can finish its own transaction.

The worker runtime cancels pending deferred delivery work when it closes admission, but retains its dependent CDI resources until the corresponding transaction synchronizations finish.

After all barrier stages settle, the driver runs the barrier cleanup callbacks, transitions to `STOPPED`, and then destroys its own `@Dependent` subscription API handle, if any. It attempts final cleanup even if earlier shutdown steps fail. When finalization must be deferred, the driver runs it on a separate thread rather than on a delivery or transaction callback stack. Use a portable `STOPPED` participant to close application-owned SDK clients, as the example does. Do not close them in `STOPPING` or just because a worker-initiated stop returned. The bridge does not close adapter-owned SDK clients.
