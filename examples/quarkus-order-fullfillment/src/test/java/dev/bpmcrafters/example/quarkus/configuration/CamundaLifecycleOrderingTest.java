package dev.bpmcrafters.example.quarkus.configuration;

import dev.bpmcrafters.example.quarkus.DomainTestData;
import dev.bpmcrafters.example.quarkus.adapter.OrderMapper;
import dev.bpmcrafters.example.quarkus.application.port.in.ManageNotifications;
import dev.bpmcrafters.example.quarkus.domain.Notification;
import dev.bpmcrafters.processengineapi.CommonRestrictions;
import dev.bpmcrafters.processengineapi.Empty;
import dev.bpmcrafters.processengineapi.impl.task.SubscriptionRepository;
import dev.bpmcrafters.processengineapi.impl.task.TaskSubscriptionHandle;
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.ProcessApplicationStoppedEvent;
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.ProcessApplicationStoppingEvent;
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.QuarkusProcessApplicationLifecycleDriver;
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.TaskSubscriptionRegistrationEvent;
import dev.bpmcrafters.processengineapi.task.ServiceTaskCompletionApi;
import dev.bpmcrafters.processengineapi.task.TaskInformation;
import dev.bpmcrafters.processengineapi.task.TaskType;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.worker.JobWorker;
import io.camunda.client.api.worker.JobWorkerBuilderStep1;
import io.camunda.client.api.worker.JobWorkerBuilderStep1.JobWorkerBuilderStep2;
import io.camunda.client.api.worker.JobWorkerBuilderStep1.JobWorkerBuilderStep3;
import io.camunda.zeebe.protocol.Protocol;
import io.quarkus.arc.Arc;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Alternative;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import static dev.bpmcrafters.example.quarkus.adapter.NotificationMapper.DELAYED_INVENTORY;
import static dev.bpmcrafters.example.quarkus.adapter.NotificationMapper.PROCESS_ID;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@QuarkusTest
@TestProfile(CamundaLifecycleOrderingTest.Profile.class)
class CamundaLifecycleOrderingTest {
  private static final List<String> SERVICE_TOPICS = List.of("retrievePayment", "fetchGoods", "shipGoods");
  private static final ThreadLocal<Boolean> DELIVERING = new ThreadLocal<>();

  @Inject QuarkusProcessApplicationLifecycleDriver driver;
  @Inject SubscriptionRepository repository;
  @Inject Engine engine;

  public static class Profile implements QuarkusTestProfile {
    @Override
    public Set<Class<?>> getEnabledAlternatives() { return Set.of(Engine.class); }

    @Override
    public Map<String, String> getConfigOverrides() {
      return Map.of("dev.bpm-crafters.process-api.lifecycle.enabled", "true",
        "dev.bpm-crafters.process-api.worker.enabled", "true", "example.camunda.startup-enabled", "true");
    }
  }

  @Test
  void discoversWorkersAndDrainsReentrantNotificationBeforeDisposalEvenIfObserversFail() throws Exception {
    assertThat(engine.opened()).containsExactlyInAnyOrderElementsOf(
      List.of("retrievePayment", "fetchGoods", "shipGoods", Protocol.USER_TASK_JOB_TYPE));
    final var registrations = repository.getTaskSubscriptions();
    final var shipping = registrations.stream()
      .filter(task -> "shipGoods".equals(task.getTaskDescriptionKey())).findFirst().orElseThrow();
    final var notification = registrations.stream()
      .filter(task -> task.getTaskType() == TaskType.USER).findFirst().orElseThrow();
    final var order = OrderMapper.toWire(DomainTestData.order());
    notification.getTermination().accept(notificationTask("before-stop"));
    final var received = CompletableFuture.runAsync(() ->
      notification.getAction().accept(notificationTask("held"), Map.of("order", order)));
    final var delivery = CompletableFuture.runAsync(() -> {
      DELIVERING.set(true);
      try {
        shipping.getAction().accept(new TaskInformation("shipping", Map.of()), Map.of("order", order));
      } finally {
        DELIVERING.remove();
      }
    });
    final CompletableFuture<Throwable> stopped;
    try {
      engine.completionEntered().get(10, TimeUnit.SECONDS);
      engine.notificationEntered().get(10, TimeUnit.SECONDS);
      stopped = CompletableFuture.runAsync(driver::stopLifecycle).handle((ignored, failure) -> failure);
      engine.notificationClosed().get(10, TimeUnit.SECONDS);
      engine.releaseCompletion();
      delivery.get(10, TimeUnit.SECONDS);
      engine.reenterStop();
      engine.reentrantStopReturned().get(10, TimeUnit.SECONDS);
      notification.getAction().accept(notificationTask("late"), Map.of("order", order));
      notification.getTermination().accept(notificationTask("late"));
      assertThat(engine.accepted()).containsExactly("held");
      assertThat(engine.terminated()).containsExactly("before-stop");
      assertDeferredDisposal(stopped);
    } finally {
      engine.releaseCompletion();
      engine.reenterStop();
      engine.releaseNotification();
    }
    received.get(10, TimeUnit.SECONDS);
    assertThat(failures(stopped.get(10, TimeUnit.SECONDS)).map(Throwable::getMessage))
      .contains("stopping observer", "stopped observer");
    assertThat(engine.reentrantUnsubscribes()).isEqualTo(2); // One each from intake close and registration unsubscribe.
    assertThat(engine.closed()).containsExactlyInAnyOrder("services", "notifications");
    assertThat(repository.getTaskSubscriptions()).isEmpty();
  }

  private static TaskInformation notificationTask(String id) {
    return new TaskInformation(id, Map.of(CommonRestrictions.PROCESS_DEFINITION_KEY, PROCESS_ID,
      CommonRestrictions.ACTIVITY_ID, DELAYED_INVENTORY));
  }

  private void assertDeferredDisposal(CompletableFuture<Throwable> stopped) {
    engine.disposeClients();
    assertThat(engine.closed()).isEmpty();
    assertThat(stopped).isNotDone();

    // The retained STOPPED participant must not require a normal-scoped Arc proxy.
    final var bean = Arc.container().instance(CamundaBridge.class).getBean();
    Arc.container().getActiveContext(bean.getScope()).destroy(bean);
    assertThat(engine.closed()).isEmpty();
  }

  static Stream<Throwable> failures(Throwable failure) {
    if (failure == null) return Stream.empty();
    return Stream.concat(Stream.of(failure), Stream.concat(failures(failure.getCause()),
      Stream.of(failure.getSuppressed()).flatMap(CamundaLifecycleOrderingTest::failures)));
  }

  enum Fault { NONE, ACTIVATION, REGISTRATION }

  @Alternative
  @ApplicationScoped
  public static class Engine {
    private final List<String> opened = new CopyOnWriteArrayList<>();
    private final List<String> closed = new CopyOnWriteArrayList<>();
    private final CompletableFuture<Void> completionEntered = new CompletableFuture<>();
    private final CompletableFuture<Empty> completion = new CompletableFuture<>();
    private final CompletableFuture<Void> notificationClosed = new CompletableFuture<>();
    private final CompletableFuture<Void> notificationEntered = new CompletableFuture<>();
    private final CompletableFuture<Void> allowReentrantStop = new CompletableFuture<>();
    private final CompletableFuture<Void> reentrantStopReturned = new CompletableFuture<>();
    private final CompletableFuture<Void> releaseNotification = new CompletableFuture<>();
    private final List<String> accepted = new CopyOnWriteArrayList<>();
    private final List<String> terminated = new CopyOnWriteArrayList<>();
    private final AtomicInteger reentrantUnsubscribes = new AtomicInteger();
    private final IllegalStateException startupFailure = new IllegalStateException("engine startup failed");
    private Fault fault = Fault.NONE;

    @Inject SubscriptionRepository repository;
    @Inject CamundaBridge bridge;
    @Inject Instance<CamundaClient> serviceClient;
    @Inject @NotificationClient Instance<CamundaClient> notificationClient;
    @Inject QuarkusProcessApplicationLifecycleDriver driver;
    @Inject CamundaDeliveryLifecycle deliveryLifecycle;

    public List<String> opened() { return List.copyOf(opened); }
    public List<String> closed() { return List.copyOf(closed); }
    public CompletableFuture<Void> completionEntered() { return completionEntered; }
    public CompletableFuture<Void> notificationClosed() { return notificationClosed; }
    public CompletableFuture<Void> notificationEntered() { return notificationEntered; }
    public CompletableFuture<Void> reentrantStopReturned() { return reentrantStopReturned; }
    public List<String> accepted() { return List.copyOf(accepted); }
    public List<String> terminated() { return List.copyOf(terminated); }
    public int reentrantUnsubscribes() { return reentrantUnsubscribes.get(); }
    public void releaseCompletion() { completion.complete(Empty.INSTANCE); }
    public void reenterStop() { allowReentrantStop.complete(null); }
    public void releaseNotification() { releaseNotification.complete(null); }
    public void disposeClients() {
      bridge.dispose(serviceClient.get());
      bridge.disposeNotifications(notificationClient.get());
    }
    public Throwable failStartupAt(Fault fault) {
      this.fault = fault;
      releaseCompletion(); // Rollback tests never submit deliveries.
      return startupFailure;
    }

    @Produces @Singleton
    CamundaClient services() { return client("services"); }

    @Produces @Singleton @NotificationClient
    CamundaClient notifications() { return client("notifications"); }

    @Produces @Singleton
    ServiceTaskCompletionApi completion() {
      final var api = mock(ServiceTaskCompletionApi.class);
      when(api.completeTask(any())).thenAnswer(call -> {
        completionEntered.complete(null);
        return completion;
      });
      return api;
    }

    @Produces @Singleton
    ManageNotifications notificationsApi() {
      final var api = mock(ManageNotifications.class);
      doAnswer(call -> {
        acceptNotification(call.getArgument(0));
        return null;
      }).when(api).accept(any());
      doAnswer(call -> {
        terminated.add(call.getArgument(0));
        return null;
      }).when(api).terminate(anyString());
      return api;
    }

    private void acceptNotification(Notification notification) {
      accepted.add(notification.taskId());
      if (!"held".equals(notification.taskId())) return;
      DELIVERING.set(true);
      try {
        notificationEntered.complete(null);
        allowReentrantStop.join();
        driver.stopLifecycle();
        reentrantStopReturned.complete(null);
        releaseNotification.join();
      } finally {
        DELIVERING.remove();
      }
    }

    void register(@Observes @Priority(3000) TaskSubscriptionRegistrationEvent event) {
      if (fault != Fault.REGISTRATION) return;
      assertThat(repository.getTaskSubscriptions()).hasSize(4); // Fail after the regular registrations.
      serviceClient.get();
      throw startupFailure;
    }

    void stop(@Observes ProcessApplicationStoppingEvent event) { throw new IllegalStateException("stopping observer"); }
    void stopped(@Observes ProcessApplicationStoppedEvent event) { throw new IllegalStateException("stopped observer"); }

    private CamundaClient client(String name) {
      final var client = mock(CamundaClient.class);
      when(client.newWorker()).thenAnswer(call -> worker());
      doAnswer(call -> {
        // CamundaClient.close() waits for its SDK executor to terminate.
        assertThat(DELIVERING.get()).as("closing on the current delivery stack").isNull();
        assertThat(completion).isDone();
        if (notificationEntered.isDone()) assertThat(releaseNotification).isDone();
        assertThat(repository.getTaskSubscriptions()).isEmpty();
        closed.add(name);
        if (fault != Fault.NONE) throw new IllegalStateException(name + " close failed");
        return null;
      }).when(client).close();
      return bridge.own(client);
    }

    private JobWorkerBuilderStep1 worker() {
      final var type = mock(JobWorkerBuilderStep1.class);
      when(type.jobType(anyString())).thenAnswer(call -> workerFor(call.getArgument(0)));
      return type;
    }

    private JobWorkerBuilderStep2 workerFor(String topic) {
      final var handler = mock(JobWorkerBuilderStep2.class);
      final var options = mock(JobWorkerBuilderStep3.class, RETURNS_SELF);
      when(handler.handler(any())).thenReturn(options);
      when(options.open()).thenAnswer(call -> {
        assertThat(repository.getTaskSubscriptions()).filteredOn(task -> task.getTaskType() == TaskType.USER).hasSize(1);
        assertThat(repository.getTaskSubscriptions()).filteredOn(task -> task.getTaskType() == TaskType.EXTERNAL)
          .extracting(TaskSubscriptionHandle::getTaskDescriptionKey).containsExactlyInAnyOrderElementsOf(SERVICE_TOPICS);
        if (fault == Fault.ACTIVATION && Protocol.USER_TASK_JOB_TYPE.equals(topic)) throw startupFailure;
        opened.add(topic);
        final var worker = mock(JobWorker.class);
        if (Protocol.USER_TASK_JOB_TYPE.equals(topic)) {
          doAnswer(close -> {
            assertThat(deliveryLifecycle.isShutdownCallback()).isTrue();
            driver.stopLifecycle();
            reentrantUnsubscribes.incrementAndGet();
            notificationClosed.complete(null);
            return null;
          }).when(worker).close();
        }
        return worker;
      });
      return handler;
    }
  }
}
