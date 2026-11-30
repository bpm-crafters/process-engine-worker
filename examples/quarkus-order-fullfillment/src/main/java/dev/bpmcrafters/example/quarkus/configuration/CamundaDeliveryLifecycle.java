package dev.bpmcrafters.example.quarkus.configuration;

import dev.bpmcrafters.example.quarkus.adapter.in.worker.NotificationIntake;
import dev.bpmcrafters.processengineapi.Empty;
import dev.bpmcrafters.processengineapi.adapter.c8.task.delivery.SubscribingRefreshingZeebeJobUserTaskDelivery;
import dev.bpmcrafters.processengineapi.adapter.c8.task.delivery.SubscribingServiceTaskDelivery;
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.LifecycleShutdownBarrier;
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.LifecycleShutdownParticipant;
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.ProcessApplicationRunningEvent;
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.TaskSubscriptionRegistrationEvent;
import dev.bpmcrafters.processengineapi.task.*;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Singleton;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

@Singleton
public class CamundaDeliveryLifecycle implements LifecycleShutdownParticipant {
  private record Registration(TaskSubscriptionApi api, TaskSubscription handle) {
    CompletableFuture<Empty> unsubscribe() { return api.unsubscribe(new UnsubscribeFromTaskCmd(handle)); }
  }

  private static final class Refresh extends ScheduledThreadPoolExecutor {
    private final CompletableFuture<Void> terminated = new CompletableFuture<>();

    Refresh() {
      super(1, task -> {
        final Thread thread = new Thread(task, "order-user-task-refresh");
        thread.setDaemon(true);
        return thread;
      });
    }

    @Override
    protected void terminated() { terminated.complete(null); }
  }

  private static final class NotificationCallbacks {
    private final ThreadLocal<Boolean> inside = new ThreadLocal<>();
    private final CompletableFuture<Void> drained = new CompletableFuture<>();
    private boolean closed;
    private int active;

    void invoke(Runnable callback) {
      synchronized (this) {
        if (closed) return;
        active++;
      }
      final boolean nested = isCurrent();
      inside.set(true);
      try {
        callback.run();
      } finally {
        if (!nested) inside.remove();
        leave();
      }
    }

    boolean isCurrent() { return Boolean.TRUE.equals(inside.get()); }

    CompletableFuture<Void> closeAdmission() {
      final boolean idle;
      synchronized (this) {
        closed = true;
        idle = active == 0;
      }
      if (idle) drained.complete(null);
      return drained;
    }

    private void leave() {
      final boolean idle;
      synchronized (this) {
        active--;
        idle = closed && active == 0;
      }
      if (idle) drained.complete(null);
    }
  }

  private final boolean enabled;
  private final NotificationIntake intake;
  private final Instance<SubscribingServiceTaskDelivery> services;
  private final Instance<SubscribingRefreshingZeebeJobUserTaskDelivery> users;
  private final ThreadLocal<Boolean> teardownCallback = new ThreadLocal<>();
  private final NotificationCallbacks callbacks = new NotificationCallbacks();
  private Refresh refresh;
  private SubscribingRefreshingZeebeJobUserTaskDelivery startedUsers;
  private Registration registration;

  public CamundaDeliveryLifecycle(@ConfigProperty(name = "example.camunda.startup-enabled", defaultValue = "true") boolean enabled,
      NotificationIntake intake, Instance<SubscribingServiceTaskDelivery> services,
      Instance<SubscribingRefreshingZeebeJobUserTaskDelivery> users) {
    this.enabled = enabled;
    this.intake = intake;
    this.services = services;
    this.users = users;
  }

  public void register(@Observes TaskSubscriptionRegistrationEvent event) {
    if (!enabled) return;
    final TaskSubscriptionApi api = event.getTaskSubscriptionApi();
    final var command = intake.command();
    final var managed = command.copy(command.getRestrictions(), command.getTaskType(), command.getTaskDescriptionKey(),
      command.getPayloadDescription(), (task, payload) -> callbacks.invoke(() -> command.getAction().accept(task, payload)),
      task -> callbacks.invoke(() -> command.getTermination().accept(task)));
    registration = new Registration(api, api.subscribeForTask(managed).join());
  }

  public void activate(@Observes ProcessApplicationRunningEvent event) {
    if (!enabled) return;
    services.get().subscribe(); // Both deliveries snapshot the fully registered subscription repository.
    final var delivery = users.get();
    startedUsers = delivery;
    delivery.subscribe();
    refresh = new Refresh();
    refresh.scheduleWithFixedDelay(() -> refresh(delivery), 5, 5, TimeUnit.SECONDS);
  }

  private void refresh(SubscribingRefreshingZeebeJobUserTaskDelivery delivery) {
    inTeardownCallback(() -> {
      refreshSafely(delivery::refresh);
      return null;
    });
  }

  private <T> T inTeardownCallback(Supplier<T> callback) {
    final var previous = teardownCallback.get();
    teardownCallback.set(true);
    try {
      return callback.get();
    } finally {
      if (previous == null) teardownCallback.remove();
      else teardownCallback.set(previous);
    }
  }

  @Override
  public boolean isShutdownCallback() { return callbacks.isCurrent() || Boolean.TRUE.equals(teardownCallback.get()); }

  @Override
  public LifecycleShutdownBarrier beginShutdown() {
    final var callbacksDrained = callbacks.closeAdmission();
    final var scheduler = refresh;
    final var delivery = startedUsers;
    final var registered = registration;
    refresh = null;
    startedUsers = null;
    registration = null;
    final var drained = drainNotification(() -> {
      if (scheduler == null) return CompletableFuture.completedFuture(null);
      scheduler.shutdownNow();
      return scheduler.terminated;
    }, () -> inTeardownCallback(() -> {
      if (delivery != null) delivery.unsubscribeAll();
      return null;
    }), () -> registered == null ? CompletableFuture.completedFuture(null) : inTeardownCallback(registered::unsubscribe),
      ForkJoinPool.commonPool());
    return new LifecycleShutdownBarrier(drained.thenCombine(callbacksDrained, (cleanup, callbacks) -> null),
      CompletableFuture.completedFuture(null), () -> { });
  }

  static CompletableFuture<Void> drainNotification(Supplier<CompletableFuture<?>> stopRefresh, Runnable stopIntake,
      Supplier<CompletableFuture<?>> unsubscribe, Executor executor) {
    // Adapter cleanup must run after refresh and off both the portable and executor locks.
    return attempt(stopRefresh).thenComposeAsync(refreshFailure -> {
      final var intakeStopped = attempt(() -> {
        stopIntake.run();
        return CompletableFuture.completedFuture(null);
      });
      return intakeStopped.thenCombine(attempt(unsubscribe),
        (intakeFailure, unsubscribeFailure) -> combine(combine(refreshFailure, intakeFailure), unsubscribeFailure));
    }, executor).thenAccept(failure -> {
      if (failure != null) throw new CompletionException(failure);
    });
  }

  private static CompletableFuture<Throwable> attempt(Supplier<CompletableFuture<?>> action) {
    try {
      return action.get().handle((ignored, failure) ->
        failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure);
    } catch (Throwable failure) {
      return CompletableFuture.completedFuture(failure);
    }
  }

  private static Throwable combine(Throwable first, Throwable next) {
    if (first == null) return next;
    if (next != null && first != next) first.addSuppressed(next);
    return first;
  }

  public static void refreshSafely(Runnable action) {
    try {
      action.run();
    } catch (Exception exception) {
      Logger.getLogger(CamundaDeliveryLifecycle.class).warn("User task refresh failed; retrying next cycle", exception);
    }
  }
}
