package dev.bpmcrafters.example.quarkus.configuration;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.bpmcrafters.example.quarkus.adapter.in.worker.NotificationIntake;
import dev.bpmcrafters.example.quarkus.application.port.in.ManageNotifications;
import dev.bpmcrafters.processengineapi.Empty;
import dev.bpmcrafters.processengineapi.adapter.c8.task.delivery.SubscribingRefreshingZeebeJobUserTaskDelivery;
import dev.bpmcrafters.processengineapi.adapter.c8.task.delivery.SubscribingServiceTaskDelivery;
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycleContext;
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase;
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.ProcessApplicationRunningEvent;
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.TaskSubscriptionRegistrationEvent;
import dev.bpmcrafters.processengineapi.task.*;
import io.camunda.client.CamundaClient;
import jakarta.enterprise.inject.Disposes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Qualifier;
import org.junit.jupiter.api.Test;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class CamundaLifecycleTest {
  private static final ProcessApplicationLifecycleContext STOPPED = new ProcessApplicationLifecycleContext(ProcessApplicationPhase.STOPPED);

  @SuppressWarnings("unchecked")
  private <T> Instance<T> instance(T value) {
    final Instance<T> instance = mock(Instance.class);
    when(instance.get()).thenReturn(value);
    return instance;
  }

  @SuppressWarnings("unchecked")
  private <T> Instance<T> forbidden() {
    return mock(Instance.class, call -> { throw new AssertionError("Disabled lifecycle resolved " + call.getMethod()); });
  }

  private NotificationIntake intake() { return new NotificationIntake(new ObjectMapper(), mock(ManageNotifications.class)); }

  @Test
  void disabledLifecycleNeverResolvesEngineBeansEvenWithComposedApplicationServices() throws Exception {
    final var composition = new ApplicationComposition();
    final var notifications = composition.notifications(new dev.bpmcrafters.example.quarkus.adapter.out.memory.InMemoryNotificationStore(),
      task -> { throw new AssertionError("Unused completion resolved"); });
    final var api = mock(TaskSubscriptionApi.class);
    final var lifecycle = new CamundaDeliveryLifecycle(false, new NotificationIntake(new ObjectMapper(), notifications), forbidden(), forbidden());
    lifecycle.register(new TaskSubscriptionRegistrationEvent(api));
    lifecycle.activate(new ProcessApplicationRunningEvent());
    lifecycle.beginShutdown().getDrained().toCompletableFuture().get(10, TimeUnit.SECONDS);
    new CamundaBridge().onPhase(STOPPED);
    verifyNoInteractions(api);
  }

  @Test
  void ownedClientClosesOnceAcrossShutdownAndDisposerFallback() {
    final var client = mock(CamundaClient.class);
    final var bridge = new CamundaBridge();
    bridge.closeOwned();
    bridge.own(client);
    bridge.own(client);
    bridge.onPhase(STOPPED);
    bridge.dispose(client);
    bridge.closeOwned();
    verify(client, times(1)).close();
  }

  @Test
  void bothClientsCloseOnceAfterDrainAndRepeatedDisposers() {
    final var service = mock(CamundaClient.class);
    final var notification = mock(CamundaClient.class);
    final var bridge = new CamundaBridge();
    bridge.own(service);
    bridge.own(notification);
    verifyNoInteractions(service, notification);
    bridge.onPhase(STOPPED);
    bridge.dispose(service);
    bridge.disposeNotifications(notification);
    bridge.onPhase(STOPPED);
    verify(service, times(1)).close();
    verify(notification, times(1)).close();
  }

  @Test
  void productionClientsKeepServiceAndNotificationExecutionPoolsSeparate() {
    final var bridge = new CamundaBridge();
    try {
      final var service = bridge.client(new ObjectMapper(), "http://127.0.0.1:1", "http://127.0.0.1:2");
      final var notification = bridge.notificationClient(new ObjectMapper(), "http://127.0.0.1:1", "http://127.0.0.1:2");
      assertThat(service).isNotSameAs(notification);
      assertThat(service.getConfiguration().getNumJobWorkerExecutionThreads()).isEqualTo(4);
      assertThat(notification.getConfiguration().getNumJobWorkerExecutionThreads()).isEqualTo(1);
    } finally {
      bridge.closeOwned();
    }
  }

  @Test
  void eitherQualifiedDisposerClosesBothClientsWithoutShutdownEvent() {
    for (final boolean notificationsFirst : List.of(false, true)) {
      final var service = mock(CamundaClient.class);
      final var notification = mock(CamundaClient.class);
      final var bridge = new CamundaBridge();
      bridge.own(service);
      bridge.own(notification);
      if (notificationsFirst) bridge.disposeNotifications(notification);
      else bridge.dispose(service);
      bridge.dispose(service);
      bridge.disposeNotifications(notification);
      verify(service, times(1)).close();
      verify(notification, times(1)).close();
    }
  }

  @Test
  void closeFailureDoesNotLeakOtherClientOrRetryAndSuppressesDistinctFailure() {
    final var service = mock(CamundaClient.class);
    final var notification = mock(CamundaClient.class);
    final var first = new IllegalStateException("service failed");
    final var second = new IllegalStateException("notification failed");
    doThrow(first).when(service).close();
    doThrow(second).when(notification).close();
    final var bridge = new CamundaBridge();
    bridge.own(service);
    bridge.own(notification);
    assertThatThrownBy(() -> bridge.onPhase(STOPPED)).isSameAs(first).hasSuppressedException(second);
    bridge.dispose(service);
    bridge.disposeNotifications(notification);
    verify(service, times(1)).close();
    verify(notification, times(1)).close();
  }

  @Test
  void sharedCloseErrorIsNotSelfSuppressedAndErrorsStillCloseAll() {
    final var first = mock(CamundaClient.class);
    final var second = mock(CamundaClient.class);
    final var failure = new AssertionError("close");
    doThrow(failure).when(first).close();
    doThrow(failure).when(second).close();
    final var bridge = new CamundaBridge();
    bridge.own(first);
    bridge.own(second);
    assertThatThrownBy(bridge::closeOwned).isSameAs(failure);
    assertThat(failure.getSuppressed()).isEmpty();
    verify(second).close();
    bridge.closeOwned();
  }

  @Test
  void concurrentOwnershipAndShutdownCloseEachIdentityOnce() throws Exception {
    final var clients = List.of(mock(CamundaClient.class), mock(CamundaClient.class));
    final var bridge = new CamundaBridge();
    CompletableFuture.allOf(clients.stream().map(client -> CompletableFuture.runAsync(() -> bridge.own(client)))
      .toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);
    CompletableFuture.allOf(clients.stream().map(client -> CompletableFuture.runAsync(() -> { bridge.own(client); bridge.closeOwned(); }))
      .toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);
    clients.forEach(client -> verify(client, times(1)).close());
  }

  private Method bridgeMethod(String name) {
    return Arrays.stream(CamundaBridge.class.getMethods()).filter(method -> method.getName().equals(name)).findFirst().orElseThrow();
  }

  @Test
  void notificationQualifierIsolatesProducerDeliveryCompletionAndDisposer() {
    assertThat(NotificationClient.class.isAnnotationPresent(Qualifier.class)).isTrue();
    assertThat(bridgeMethod("notificationClient").isAnnotationPresent(NotificationClient.class)).isTrue();
    assertThat(bridgeMethod("client").isAnnotationPresent(NotificationClient.class)).isFalse();
    for (final String method : List.of("userDelivery", "userCompletion", "disposeNotifications")) {
      assertThat(bridgeMethod(method).getParameters()[0].isAnnotationPresent(NotificationClient.class)).as(method).isTrue();
    }
    for (final String method : List.of("serviceDelivery", "serviceCompletion", "startProcess", "deployment", "dispose")) {
      assertThat(bridgeMethod(method).getParameters()[0].isAnnotationPresent(NotificationClient.class)).as(method).isFalse();
    }
    for (final String method : List.of("dispose", "disposeNotifications")) {
      assertThat(bridgeMethod(method).getParameters()[0].isAnnotationPresent(Disposes.class)).isTrue();
    }
  }

  @Test
  void notificationCleanupWaitsForActiveRefreshBeforeUnsubscribingIntake() {
    final var refreshReleased = new CompletableFuture<Void>();
    final var unsubscribed = new CompletableFuture<Empty>();
    final var calls = new ArrayList<String>();
    final var drained = CamundaDeliveryLifecycle.drainNotification(() -> {
      calls.add("request refresh stop");
      return refreshReleased;
    }, () -> calls.add("close intake"), () -> {
      calls.add("unsubscribe registration");
      return unsubscribed;
    }, Runnable::run);

    assertThat(calls).containsExactly("request refresh stop");
    assertThat(drained).isNotDone();

    refreshReleased.complete(null);
    assertThat(calls).containsExactly("request refresh stop", "close intake", "unsubscribe registration");
    assertThat(drained).isNotDone();

    unsubscribed.complete(Empty.INSTANCE);
    assertThat(drained).isCompletedWithValue(null);
  }

  @Test
  void refreshStopFailureDoesNotSkipIntakeOrRegistrationCleanup() {
    final var refreshFailure = new IllegalStateException("refresh stop failed");
    final var intakeFailure = new IllegalStateException("intake close failed");
    final var unsubscribeFailure = new IllegalStateException("unsubscribe failed");

    final var drained = CamundaDeliveryLifecycle.drainNotification(() -> CompletableFuture.failedFuture(refreshFailure),
      () -> { throw intakeFailure; }, () -> CompletableFuture.failedFuture(unsubscribeFailure), Runnable::run);

    assertThatThrownBy(drained::join).hasCause(refreshFailure);
    assertThat(refreshFailure.getSuppressed()).containsExactly(intakeFailure, unsubscribeFailure);
  }

  @Test
  void completionExceptionWithoutCauseRemainsThePrimaryCleanupFailure() {
    final var refreshFailure = new CompletionException("refresh stop failed without cause", null);
    final var intakeFailure = new IllegalStateException("intake close failed");
    final var unsubscribeFailure = new IllegalStateException("unsubscribe failed");

    final var drained = CamundaDeliveryLifecycle.drainNotification(() -> CompletableFuture.failedFuture(refreshFailure),
      () -> { throw intakeFailure; }, () -> CompletableFuture.failedFuture(unsubscribeFailure), Runnable::run);

    assertThatThrownBy(drained::join).hasCause(refreshFailure);
    assertThat(refreshFailure.getSuppressed()).containsExactly(intakeFailure, unsubscribeFailure);
  }

  @Test
  void shutdownAwaitsUnsubscribeOfTheExactRegistrationClientEvenAfterIntakeCloseFails() {
    final var users = mock(SubscribingRefreshingZeebeJobUserTaskDelivery.class);
    final var subscriptions = mock(TaskSubscriptionApi.class);
    final var handle = new TaskSubscription() { };
    final var unsubscribe = new CompletableFuture<Empty>();
    when(subscriptions.subscribeForTask(any())).thenReturn(CompletableFuture.completedFuture(handle));
    when(subscriptions.unsubscribe(argThat(command -> command.getSubscription() == handle))).thenReturn(unsubscribe);
    final var closeFailure = new IllegalStateException("intake close failed");
    final var unsubscribeFailure = new IllegalStateException("subscription cleanup failed");
    doThrow(closeFailure).when(users).unsubscribeAll();
    final var lifecycle = new CamundaDeliveryLifecycle(true, intake(),
      instance(mock(SubscribingServiceTaskDelivery.class)), instance(users));

    lifecycle.register(new TaskSubscriptionRegistrationEvent(subscriptions));
    lifecycle.activate(new ProcessApplicationRunningEvent());
    final var drained = lifecycle.beginShutdown().getDrained().toCompletableFuture();
    assertThat(drained).isNotDone();
    unsubscribe.completeExceptionally(unsubscribeFailure);
    assertThatThrownBy(() -> drained.get(10, TimeUnit.SECONDS))
      .hasCause(closeFailure);
    assertThat(closeFailure).hasSuppressedException(unsubscribeFailure);
    verify(subscriptions).unsubscribe(argThat(command -> command.getSubscription() == handle));
  }

  @Test
  void refreshExceptionDoesNotPreventNextCycle() {
    final var calls = new AtomicInteger();
    CamundaDeliveryLifecycle.refreshSafely(() -> { calls.incrementAndGet(); throw new IllegalStateException("temporary"); });
    CamundaDeliveryLifecycle.refreshSafely(calls::incrementAndGet);
    assertThat(calls).hasValue(2);
  }
}
