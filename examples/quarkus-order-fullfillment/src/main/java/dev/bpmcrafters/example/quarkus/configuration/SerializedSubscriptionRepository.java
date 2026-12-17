package dev.bpmcrafters.example.quarkus.configuration;

import dev.bpmcrafters.processengineapi.impl.task.SubscriptionRepository;
import dev.bpmcrafters.processengineapi.impl.task.TaskSubscriptionHandle;
import dev.bpmcrafters.processengineapi.task.TaskType;
import java.util.List;

/** The adapter shares one mutable subscription list across service and notification shutdown. */
final class SerializedSubscriptionRepository implements SubscriptionRepository {
  private final SubscriptionRepository delegate;

  SerializedSubscriptionRepository(SubscriptionRepository delegate) { this.delegate = delegate; }

  // Only the subscription list needs serialization. The active-task index is already concurrent.
  @Override
  public synchronized List<TaskSubscriptionHandle> getTaskSubscriptions() { return delegate.getTaskSubscriptions(); }

  @Override
  public synchronized void createTaskSubscription(TaskSubscriptionHandle subscription) {
    delegate.createTaskSubscription(subscription);
  }

  @Override
  public synchronized void deleteTaskSubscription(TaskSubscriptionHandle subscription) {
    delegate.deleteTaskSubscription(subscription);
  }

  @Override
  public TaskSubscriptionHandle getActiveSubscriptionForTask(String taskId) {
    return delegate.getActiveSubscriptionForTask(taskId);
  }

  @Override
  public void activateSubscriptionForTask(String taskId, TaskSubscriptionHandle subscription) {
    delegate.activateSubscriptionForTask(taskId, subscription);
  }

  @Override
  public TaskSubscriptionHandle deactivateSubscriptionForTask(String taskId) {
    return delegate.deactivateSubscriptionForTask(taskId);
  }

  @Override
  public List<String> getDeliveredTaskIds(TaskType taskType) { return delegate.getDeliveredTaskIds(taskType); }
}
