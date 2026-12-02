package dev.bpmcrafters.example.quarkus.configuration;

import dev.bpmcrafters.example.quarkus.configuration.CamundaLifecycleOrderingTest.Engine;
import dev.bpmcrafters.example.quarkus.configuration.CamundaLifecycleOrderingTest.Fault;
import dev.bpmcrafters.processengineapi.impl.task.SubscriptionRepository;
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycle;
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycleParticipant;
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase;
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.LifecycleActivation;
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.LifecycleShutdownParticipant;
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.ProcessEngineApiLifecycleEvent;
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.QuarkusProcessApplicationLifecycleDriver;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.Alternative;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.junit.jupiter.api.Test;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import static dev.bpmcrafters.example.quarkus.configuration.CamundaLifecycleOrderingTest.failures;
import static org.assertj.core.api.Assertions.*;

/** Each failure starts from a fresh application; the driver is intentionally one-shot. */
abstract class CamundaLifecycleRollbackChecks {
  @Inject QuarkusProcessApplicationLifecycleDriver driver;
  @Inject ProcessApplicationLifecycle lifecycle;
  @Inject SubscriptionRepository repository;
  @Inject Engine engine;

  void assertRollback(Fault fault) {
    assertThat(lifecycle.getPhase()).isEqualTo(ProcessApplicationPhase.NOT_STARTED);
    final var original = engine.failStartupAt(fault);
    final var failure = catchThrowable(driver::startLifecycle);
    assertThat(failure).isSameAs(original);
    assertThat(failures(failure).map(Throwable::getMessage))
      .contains("stopping observer", "stopped observer", "services close failed", "notifications close failed");
    assertThat(lifecycle.getPhase()).isEqualTo(ProcessApplicationPhase.STOPPED);
    assertThat(repository.getTaskSubscriptions()).isEmpty();
    assertThat(engine.closed()).containsExactlyInAnyOrder("services", "notifications");
  }

  public static class ManualStartupProfile extends CamundaLifecycleOrderingTest.Profile {
    @Override
    public Map<String, String> getConfigOverrides() {
      final var config = new HashMap<>(super.getConfigOverrides());
      // Exclude only the original observer bean; the producer below uses the same driver class without raw-event observers.
      config.put("quarkus.arc.exclude-types", QuarkusProcessApplicationLifecycleDriver.class.getName());
      return config;
    }

    @Override
    public Set<Class<?>> getEnabledAlternatives() { return Set.of(Engine.class, ManualDriver.class); }
  }

  @Alternative
  @ApplicationScoped
  public static class ManualDriver {
    @Produces @Singleton
    QuarkusProcessApplicationLifecycleDriver driver(ProcessApplicationLifecycle lifecycle,
        Event<ProcessEngineApiLifecycleEvent> events, @Any Instance<ProcessApplicationLifecycleParticipant> participants,
        @Any Instance<LifecycleActivation> activation, @Any Instance<LifecycleShutdownParticipant> shutdownParticipants) {
      return new QuarkusProcessApplicationLifecycleDriver(lifecycle, events, participants, activation, shutdownParticipants);
    }
  }
}

@QuarkusTest
@TestProfile(CamundaLifecycleRollbackTest.Profile.class)
class CamundaLifecycleRollbackTest extends CamundaLifecycleRollbackChecks {
  public static class Profile extends ManualStartupProfile { }

  @Test
  void rollsBackAllRegistrationsAndClosesBothClientsAfterPartialActivation() {
    assertRollback(Fault.ACTIVATION);
    assertThat(engine.opened()).containsExactlyInAnyOrder("retrievePayment", "fetchGoods", "shipGoods");
  }
}

@QuarkusTest
@TestProfile(CamundaRegistrationRollbackTest.Profile.class)
class CamundaRegistrationRollbackTest extends CamundaLifecycleRollbackChecks {
  public static class Profile extends ManualStartupProfile { }

  @Test
  void releasesRegistrationsAndClosesBothClientsWithoutActivatingDelivery() {
    assertRollback(Fault.REGISTRATION);
    assertThat(engine.opened()).isEmpty();
  }
}
