package dev.bpmcrafters.example.quarkus.configuration;

import dev.bpmcrafters.processengineapi.Empty;
import dev.bpmcrafters.processengineapi.MetaInfo;
import dev.bpmcrafters.processengineapi.MetaInfoAware;
import dev.bpmcrafters.processengineapi.adapter.c8.task.SubscribingUserTaskDelivery;
import dev.bpmcrafters.processengineapi.adapter.c8.task.subscription.C8TaskSubscriptionApiImpl;
import dev.bpmcrafters.processengineapi.impl.task.AbstractTaskSubscriptionApiImpl;
import dev.bpmcrafters.processengineapi.impl.task.SubscriptionRepository;
import dev.bpmcrafters.processengineapi.task.SubscribeForTaskCmd;
import dev.bpmcrafters.processengineapi.task.TaskSubscription;
import dev.bpmcrafters.processengineapi.task.TaskSubscriptionApi;
import dev.bpmcrafters.processengineapi.task.UnsubscribeFromTaskCmd;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import static dev.bpmcrafters.processengineapi.CommonRestrictions.*;

/** Registers with API 1.8 while retaining the published C8 adapter's unsubscribe and metadata behavior. */
final class C8SubscriptionCompatibility implements TaskSubscriptionApi {
  private static final Set<String> COMMON_RESTRICTIONS =
    Set.of(TENANT_ID, ACTIVITY_ID, EXECUTION_ID, PROCESS_INSTANCE_ID, PROCESS_DEFINITION_ID);

  private final C8TaskSubscriptionApiImpl adapter;
  private final Registrar service;
  private final Registrar notification;

  C8SubscriptionCompatibility(SubscriptionRepository repository, SubscribingUserTaskDelivery delivery) {
    adapter = new C8TaskSubscriptionApiImpl(repository, delivery);
    service = new Registrar(repository, WORKER_LOCK_DURATION_IN_MILLISECONDS);
    notification = new Registrar(repository, PROCESS_DEFINITION_KEY);
  }

  @Override
  public Set<String> getSupportedRestrictions() { return COMMON_RESTRICTIONS; }

  @Override
  public CompletableFuture<TaskSubscription> subscribeForTask(SubscribeForTaskCmd command) {
    final var registrar = switch (command.getTaskType()) {
      case EXTERNAL -> service;
      case USER -> notification;
    };
    return registrar.subscribeForTask(command);
  }

  @Override
  public CompletableFuture<Empty> unsubscribe(UnsubscribeFromTaskCmd command) { return adapter.unsubscribe(command); }

  @Override
  public MetaInfo meta(MetaInfoAware instance) { return adapter.meta(instance); }

  /** Portable validation for one delivery strategy, without extending the shared public capability set. */
  private final class Registrar extends AbstractTaskSubscriptionApiImpl {
    private final Set<String> restrictions;

    Registrar(SubscriptionRepository repository, String additionalRestriction) {
      super(repository);
      final var supported = new HashSet<>(COMMON_RESTRICTIONS);
      supported.add(additionalRestriction);
      restrictions = Set.copyOf(supported);
    }

    @Override
    public Set<String> getSupportedRestrictions() { return restrictions; }

    @Override
    public MetaInfo meta(MetaInfoAware instance) { return C8SubscriptionCompatibility.this.meta(instance); }
  }
}
