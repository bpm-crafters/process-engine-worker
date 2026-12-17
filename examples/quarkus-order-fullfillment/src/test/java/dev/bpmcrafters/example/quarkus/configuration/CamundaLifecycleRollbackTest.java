package dev.bpmcrafters.example.quarkus.configuration;

import dev.bpmcrafters.example.quarkus.configuration.CamundaLifecycleOrderingTest.Fault;
import io.quarkus.runtime.QuarkusApplication;
import io.quarkus.runtime.annotations.QuarkusMain;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.main.Launch;
import io.quarkus.test.junit.main.LaunchResult;
import io.quarkus.test.junit.main.QuarkusMainTest;
import org.junit.jupiter.api.Test;
import java.util.HashMap;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;

/** Launch a fresh application for each startup failure and let the standalone bridge handle rollback. */
abstract class CamundaLifecycleRollbackChecks {
  static void assertRollback(LaunchResult result, Fault fault, String startupMessage) {
    final var output = result.getOutput() + "\n" + result.getErrorOutput();
    assertThat(output).contains("Camunda rollback complete: " + fault, startupMessage,
      "stopping observer", "stopped observer", "services close failed", "notifications close failed");
  }

  abstract static class RollbackProfile extends CamundaLifecycleOrderingTest.Profile {
    abstract Fault fault();

    @Override
    public Map<String, String> getConfigOverrides() {
      final var config = new HashMap<>(super.getConfigOverrides());
      config.put("test.camunda.startup-fault", fault().name());
      config.put("quarkus.package.main-class", "camunda-rollback");
      return config;
    }
  }

  @QuarkusMain(name = "camunda-rollback")
  public static class RollbackMain implements QuarkusApplication {
    @Override
    public int run(String... args) {
      return 0; // Exit instead of serving HTTP if startup unexpectedly succeeds.
    }
  }
}

@QuarkusMainTest
@TestProfile(CamundaLifecycleRollbackTest.Profile.class)
class CamundaLifecycleRollbackTest extends CamundaLifecycleRollbackChecks {
  public static class Profile extends RollbackProfile {
    @Override
    Fault fault() { return Fault.ACTIVATION; }
  }

  @Test
  @Launch(exitCode = 1)
  void rollsBackAllRegistrationsAndClosesBothClientsAfterPartialActivation(LaunchResult result) {
    assertRollback(result, Fault.ACTIVATION, "activation fault after opening service workers");
  }
}

@QuarkusMainTest
@TestProfile(CamundaRegistrationRollbackTest.Profile.class)
class CamundaRegistrationRollbackTest extends CamundaLifecycleRollbackChecks {
  public static class Profile extends RollbackProfile {
    @Override
    Fault fault() { return Fault.REGISTRATION; }
  }

  @Test
  @Launch(exitCode = 1)
  void releasesRegistrationsAndClosesBothClientsWithoutActivatingDelivery(LaunchResult result) {
    assertRollback(result, Fault.REGISTRATION, "registration fault after acquiring all subscriptions");
  }
}
