package dev.bpmcrafters.example.quarkus.configuration;

import dev.bpmcrafters.example.quarkus.adapter.in.worker.NotificationIntake;
import dev.bpmcrafters.processengineapi.Empty;
import dev.bpmcrafters.processengineapi.adapter.c8.task.delivery.SubscribingRefreshingZeebeJobUserTaskDelivery;
import dev.bpmcrafters.processengineapi.adapter.c8.task.delivery.SubscribingServiceTaskDelivery;
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycleContext;
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycleParticipant;
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase;
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.ProcessApplicationRunningEvent;
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.TaskSubscriptionRegistrationEvent;
import dev.bpmcrafters.processengineapi.task.*;
import io.quarkus.runtime.ShutdownEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.BeforeDestroyed;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.Reception;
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
@Priority(100) // Close notification admission early in STOPPING.
public class CamundaDeliveryLifecycle implements ProcessApplicationLifecycleParticipant {
  private static final Logger LOG = Logger.getLogger(CamundaDeliveryLifecycle.class);
  private static final int SHUTDOWN_PRIORITY = 1999; // Drain before the bridge stops the lifecycle.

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
    private final CompletableFuture<Void> drained = new CompletableFuture<>();
    private boolean closed;
    private int active;

    void invoke(Runnable callback) {
      synchronized (this) {
        if (closed) return;
        active++;
      }
      try {
        callback.run();
      } finally {
        leave();
      }
    }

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
  private final NotificationCallbacks callbacks = new NotificationCallbacks();
  private Refresh refresh;
  private SubscribingRefreshingZeebeJobUserTaskDelivery startedUsers;
  private Registration registration;
  private CompletableFuture<Void> notificationDrain;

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
    final TaskSubscriptionApi api = event.getContext().getTaskSubscriptionApi();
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
    refresh.scheduleWithFixedDelay(() -> refreshSafely(delivery::refresh), 5, 5, TimeUnit.SECONDS);
  }

  @Override
  public int getPhase() { return ProcessApplicationPhase.STOPPING; }

  @Override
  public void onPhase(ProcessApplicationLifecycleContext context) {
    // Portable dispatch holds the coordinator monitor; cleanup can need that monitor.
    beginDrain(context.getStartupFailure());
  }

  void shutdown(@Observes(notifyObserver = Reception.IF_EXISTS) @Priority(SHUTDOWN_PRIORITY) ShutdownEvent event) {
    awaitDrain();
  }

  void beforeDestroy(@Observes(notifyObserver = Reception.IF_EXISTS) @BeforeDestroyed(ApplicationScoped.class)
      @Priority(SHUTDOWN_PRIORITY) Object event) {
    awaitDrain();
  }

  private void awaitDrain() {
    try {
      beginDrain(null).join();
    } catch (Throwable failure) {
      // Do not skip later CDI observers if starting or awaiting the drain itself fails.
      LOG.error("Failed to await notification cleanup", failure);
    }
  }

  private synchronized CompletableFuture<Void> beginDrain(Exception startupFailure) {
    if (notificationDrain != null) return notificationDrain;
    final var callbacksDrained = callbacks.closeAdmission();
    final var scheduler = refresh;
    final var delivery = startedUsers;
    final var registered = registration;
    refresh = null;
    startedUsers = null;
    registration = null;
    final var cleanup = drainNotification(() -> stopRefresh(scheduler), () -> {
      if (delivery != null) delivery.unsubscribeAll();
    }, () -> registered == null ? CompletableFuture.completedFuture(null) : registered.unsubscribe(),
      ForkJoinPool.commonPool());
    notificationDrain = CompletableFuture.allOf(cleanup, callbacksDrained)
      .exceptionally(failure -> {
        final var problem = unwrap(failure);
        if (startupFailure != null && startupFailure != problem) startupFailure.addSuppressed(problem);
        LOG.error("Failed to clean up notification delivery", problem);
        return null;
      });
    return notificationDrain;
  }

  private static CompletableFuture<Void> stopRefresh(Refresh scheduler) {
    if (scheduler == null) return CompletableFuture.completedFuture(null);
    return CompletableFuture.runAsync(scheduler::shutdownNow).thenCompose(ignored -> scheduler.terminated);
  }

  static CompletableFuture<Void> drainNotification(Supplier<CompletableFuture<?>> stopRefresh, Runnable stopIntake,
      Supplier<CompletableFuture<?>> unsubscribe, Executor executor) {
    // Run after refresh termination without executing adapter cleanup under the scheduler's lock.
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
      return action.get().handle((ignored, failure) -> unwrap(failure));
    } catch (Throwable failure) {
      return CompletableFuture.completedFuture(failure);
    }
  }

  private static Throwable unwrap(Throwable failure) {
    return failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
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
      LOG.warn("User task refresh failed; retrying next cycle", exception);
    }
  }
}
