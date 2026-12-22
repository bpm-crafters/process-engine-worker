package dev.bpmcrafters.example.quarkus.configuration;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.bpmcrafters.example.quarkus.adapter.in.worker.NotificationIntake;
import dev.bpmcrafters.example.quarkus.application.port.in.ManageNotifications;
import dev.bpmcrafters.processengineapi.Empty;
import dev.bpmcrafters.processengineapi.adapter.c8.task.delivery.SubscribingRefreshingZeebeJobUserTaskDelivery;
import dev.bpmcrafters.processengineapi.impl.task.TaskSubscriptionHandle;
import dev.bpmcrafters.processengineapi.task.SubscribeForTaskCmd;
import dev.bpmcrafters.processengineapi.task.TaskTerminationHandler;
import dev.bpmcrafters.processengineapi.task.TaskType;
import dev.bpmcrafters.processengineapi.task.UnsubscribeFromTaskCmd;
import org.junit.jupiter.api.Test;
import java.util.HashMap;
import java.util.Map;
import static dev.bpmcrafters.processengineapi.CommonRestrictions.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class CamundaSubscriptionsTest {
  @Test
  void registersWorkersAndNotificationWithPortableValidationAndUnsubscribesExactHandles() {
    final var bridge = new CamundaBridge();
    final var repository = spy(bridge.repository());
    final var delivery = mock(SubscribingRefreshingZeebeJobUserTaskDelivery.class);
    final var subscriptions = bridge.subscriptions(repository, delivery);
    final var common = Map.of(TENANT_ID, "orders", ACTIVITY_ID, "activity", EXECUTION_ID, "1",
      PROCESS_INSTANCE_ID, "2", PROCESS_DEFINITION_ID, "3");
    final var serviceRestrictions = new HashMap<>(common);
    serviceRestrictions.put(WORKER_LOCK_DURATION_IN_MILLISECONDS, "120000");
    final var intake = new NotificationIntake(new ObjectMapper(), mock(ManageNotifications.class)).command();
    final var notificationRestrictions = new HashMap<>(common);
    notificationRestrictions.putAll(intake.getRestrictions());
    final var notificationCommand = intake.copy(notificationRestrictions, intake.getTaskType(), intake.getTaskDescriptionKey(),
      intake.getPayloadDescription(), intake.getAction(), intake.getTermination());

    assertThat(subscriptions.getSupportedRestrictions()).containsExactlyInAnyOrderElementsOf(common.keySet());
    assertThat(subscriptions.areSupported(common)).isTrue();
    assertThat(subscriptions.areSupported(serviceRestrictions)).isFalse();
    assertThat(subscriptions.areSupported(notificationRestrictions)).isFalse();
    assertThat(subscriptions.areSupported(Map.of(PROCESS_DEFINITION_KEY, "orders", WORKER_LOCK_DURATION_IN_MILLISECONDS, "120000")))
      .isFalse();
    assertThatThrownBy(() -> subscriptions.subscribeForTask(service(Map.of(WITHOUT_TENANT_ID, "true"))))
      .isInstanceOf(IllegalArgumentException.class);
    final var service = (TaskSubscriptionHandle) subscriptions.subscribeForTask(service(serviceRestrictions)).join();
    final var notification = (TaskSubscriptionHandle) subscriptions.subscribeForTask(notificationCommand).join();

    assertThat(repository.getTaskSubscriptions()).containsExactly(service, notification);
    assertThat(service.getRestrictions()).isEqualTo(serviceRestrictions);
    assertThat(notification.getRestrictions()).isEqualTo(notificationCommand.getRestrictions());
    verifyNoInteractions(delivery);

    assertThat(subscriptions.unsubscribe(new UnsubscribeFromTaskCmd(notification)).join()).isSameAs(Empty.INSTANCE);
    assertThat(repository.getTaskSubscriptions()).containsExactly(service);
    assertThat(subscriptions.unsubscribe(new UnsubscribeFromTaskCmd(service)).join()).isSameAs(Empty.INSTANCE);
    assertThat(repository.getTaskSubscriptions()).isEmpty();
    verify(repository).deleteTaskSubscription(same(notification));
    verify(repository).deleteTaskSubscription(same(service));
    verify(delivery).unsubscribe(same(notification));
    verify(delivery).unsubscribe(same(service));
    verifyNoMoreInteractions(delivery);
  }

  @Test
  void rejectsRestrictionsTheSelectedDeliveryCannotEnforceBeforeRegistering() {
    final var bridge = new CamundaBridge();
    final var repository = bridge.repository();
    final var delivery = mock(SubscribingRefreshingZeebeJobUserTaskDelivery.class);
    final var subscriptions = bridge.subscriptions(repository, delivery);
    final var userWithServiceLock = new SubscribeForTaskCmd(Map.of(WORKER_LOCK_DURATION_IN_MILLISECONDS, "120000"),
      TaskType.USER, null, null, (task, payload) -> { }, (TaskTerminationHandler) task -> { });

    assertThatThrownBy(() -> subscriptions.subscribeForTask(service(Map.of(PROCESS_DEFINITION_KEY, "orders"))))
      .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(PROCESS_DEFINITION_KEY);
    assertThatThrownBy(() -> subscriptions.subscribeForTask(userWithServiceLock))
      .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(WORKER_LOCK_DURATION_IN_MILLISECONDS);
    assertThat(repository.getTaskSubscriptions()).isEmpty();
    verifyNoInteractions(delivery);
  }

  private static SubscribeForTaskCmd service(Map<String, String> restrictions) {
    return new SubscribeForTaskCmd(restrictions, TaskType.EXTERNAL, "shipGoods", null,
      (task, payload) -> { }, (TaskTerminationHandler) task -> { });
  }
}
