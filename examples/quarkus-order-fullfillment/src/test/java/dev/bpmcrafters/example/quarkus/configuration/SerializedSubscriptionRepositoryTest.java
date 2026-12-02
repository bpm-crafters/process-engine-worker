package dev.bpmcrafters.example.quarkus.configuration;

import dev.bpmcrafters.processengineapi.impl.task.SubscriptionRepository;
import dev.bpmcrafters.processengineapi.impl.task.TaskSubscriptionHandle;
import dev.bpmcrafters.processengineapi.task.TaskType;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class SerializedSubscriptionRepositoryTest {
  @Test
  void aSnapshotDoesNotChangeWhenTheProductionRepositoryRemovesSubscriptions() {
    final var repository = new CamundaBridge().repository();
    final var service = handle(TaskType.EXTERNAL, "shipGoods");
    final var notification = handle(TaskType.USER, null);
    repository.createTaskSubscription(service);
    repository.createTaskSubscription(notification);

    final var snapshot = repository.getTaskSubscriptions();
    repository.deleteTaskSubscription(service);
    repository.deleteTaskSubscription(notification);

    assertThat(snapshot).containsExactly(service, notification);
    assertThat(repository.getTaskSubscriptions()).isEmpty();
  }

  @Test
  void snapshotsAndWorkerAndNotificationMutationsUseTheSameLock() {
    final var delegate = mock(SubscriptionRepository.class);
    final var repository = new SerializedSubscriptionRepository(delegate);
    final var service = handle(TaskType.EXTERNAL, "shipGoods");
    final var notification = handle(TaskType.USER, null);
    doAnswer(call -> {
      assertThat(Thread.holdsLock(repository)).isTrue();
      return null;
    }).when(delegate).createTaskSubscription(any());
    doAnswer(call -> {
      assertThat(Thread.holdsLock(repository)).isTrue();
      return null;
    }).when(delegate).deleteTaskSubscription(any());
    when(delegate.getTaskSubscriptions()).thenAnswer(call -> {
      assertThat(Thread.holdsLock(repository)).isTrue();
      return List.of(service, notification);
    });

    repository.createTaskSubscription(service);
    repository.createTaskSubscription(notification);
    assertThat(repository.getTaskSubscriptions()).containsExactly(service, notification);
    repository.deleteTaskSubscription(service);
    repository.deleteTaskSubscription(notification);

    verify(delegate).deleteTaskSubscription(service);
    verify(delegate).deleteTaskSubscription(notification);
  }

  private static TaskSubscriptionHandle handle(TaskType type, String topic) {
    return new TaskSubscriptionHandle(type, Set.of(), Map.of(), topic, (task, payload) -> { }, task -> { });
  }
}
