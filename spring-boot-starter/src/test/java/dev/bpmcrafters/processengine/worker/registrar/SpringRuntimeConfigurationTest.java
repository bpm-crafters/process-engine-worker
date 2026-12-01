package dev.bpmcrafters.processengine.worker.registrar;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.bpmcrafters.processengine.worker.ProcessEngineWorker;
import dev.bpmcrafters.processengine.worker.configuration.ProcessEngineWorkerAutoConfiguration;
import dev.bpmcrafters.processengine.worker.configuration.ProcessEngineWorkerDeploymentAutoConfiguration;
import dev.bpmcrafters.processengine.worker.idempotency.IdempotencyRegistry;
import dev.bpmcrafters.processengine.worker.idempotency.InMemoryIdempotencyRegistry;
import dev.bpmcrafters.processengine.worker.idempotency.NoOpIdempotencyRegistry;
import dev.bpmcrafters.processengine.worker.registrar.metrics.ProcessEngineWorkerMetricsMicrometer;
import dev.bpmcrafters.processengine.worker.registrar.metrics.ProcessEngineWorkerMetricsNoOp;
import dev.bpmcrafters.processengineapi.deploy.DeploymentApi;
import dev.bpmcrafters.processengineapi.deploy.DeploymentInformation;
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycle;
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycleContext;
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycleParticipant;
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase;
import dev.bpmcrafters.processengineapi.lifecycle.TaskSubscriptionRegistrationContext;
import dev.bpmcrafters.processengineapi.springboot.lifecycle.ProcessApplicationLifecycleAutoConfiguration;
import dev.bpmcrafters.processengineapi.task.ServiceTaskCompletionApi;
import dev.bpmcrafters.processengineapi.task.TaskSubscriptionApi;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class SpringRuntimeConfigurationTest {
    private static final String PENDING_REGISTRATION_WARNING = "worker bean(s) still pending registration";
    private final TaskSubscriptionApi subscriptions = mock(TaskSubscriptionApi.class);

    @Test
    void usesNoOpMetricsWhenTheApplicationOmitsMicrometer() {
        new ApplicationContextRunner()
                .withClassLoader(new FilteredClassLoader("io.micrometer"))
                .withConfiguration(AutoConfigurations.of(ProcessEngineWorkerAutoConfiguration.class))
                .run(context -> assertThat(context.getBean(ProcessEngineWorkerMetrics.class))
                        .isSameAs(ProcessEngineWorkerMetricsNoOp.INSTANCE));
    }

    @Test
    void usesTheApplicationMeterRegistryWhenPresent() {
        new ApplicationContextRunner()
                .withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new)
                .withConfiguration(AutoConfigurations.of(ProcessEngineWorkerAutoConfiguration.class))
                .run(context -> assertThat(context.getBean(ProcessEngineWorkerMetrics.class))
                        .isInstanceOf(ProcessEngineWorkerMetricsMicrometer.class));
    }

    @Test
    void wiresDefaultsAndRegistersWorkersWhenEnabledByDefault() {
        try (final var context = context()) {
            context.refresh();
            assertThat(context.getBean(VariableConverter.class)).isInstanceOf(Jackson2VariableConverter.class);
            assertThat(context.getBean(IdempotencyRegistry.class)).isInstanceOf(NoOpIdempotencyRegistry.class);
            verifyNoInteractions(subscriptions);
            final var registrationApi = mock(TaskSubscriptionApi.class);
            when(registrationApi.subscribeForTask(any())).thenReturn(CompletableFuture.completedFuture(null));
            context.getBean(ProcessApplicationLifecycle.class)
                    .transitionTo(ProcessApplicationPhase.RUNNING, new TaskSubscriptionRegistrationContext(registrationApi));
            verify(registrationApi).subscribeForTask(any());
            verifyNoInteractions(subscriptions);
        }
    }

    @Test
    void registersLazyWorkerWhenFirstInitializedAfterLifecycleStartup() {
        try (final var context = context()) {
            context.registerBean(LazyWorker.class, definition -> definition.setLazyInit(true));
            context.refresh();
            startLifecycle(context);
            verify(subscriptions).subscribeForTask(argThat(cmd -> "configured-worker".equals(cmd.getTaskDescriptionKey())));
            verifyNoMoreInteractions(subscriptions);

            context.getBean(LazyWorker.class);

            verify(subscriptions).subscribeForTask(argThat(cmd -> "lazy-worker".equals(cmd.getTaskDescriptionKey())));
        }
    }

    @Test
    void doesNotRegisterWorkersWhenDisabled() {
        try (final var context = context(false, true)) {
            context.refresh();
            startLifecycle(context);
            assertThat(context.getBeansOfType(ProcessEngineStarterRegistrar.class)).isEmpty();
            verifyNoInteractions(subscriptions);
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void warnsAtReadinessWhenTheLifecycleWasNotDriven(final CapturedOutput output) {
        try (final var context = context(true, false)) {
            context.refresh();
            startLifecycle(context);
            assertThat(output.getAll()).doesNotContain(PENDING_REGISTRATION_WARNING);

            ready(context);

            assertThat(output.getAll()).contains("1 " + PENDING_REGISTRATION_WARNING, "SUBSCRIPTION_REGISTRATION");
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void staysQuietAtReadinessAfterRegisteringWorkers(final CapturedOutput output) {
        try (final var context = context()) {
            context.refresh();
            startLifecycle(context);
            verify(subscriptions).subscribeForTask(any());

            ready(context);

            assertThat(output.getAll()).doesNotContain(PENDING_REGISTRATION_WARNING);
        }
    }

    @Test
    void preservesCustomResolverAndRegistryBeans() {
        try (final var context = context()) {
            final var resolver = ParameterResolver.builder().build();
            final var registry = new InMemoryIdempotencyRegistry();
            context.registerBean("customResolver", ParameterResolver.class, () -> resolver);
            context.registerBean("customRegistry", IdempotencyRegistry.class, () -> registry);
            context.refresh();
            assertThat(context.getBean(ParameterResolver.class)).isSameAs(resolver);
            assertThat(context.getBean(IdempotencyRegistry.class)).isSameAs(registry);
            startLifecycle(context);
            verify(subscriptions).subscribeForTask(any());
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void warnsWhenStartupDeploymentHasNoDeploymentApi(final CapturedOutput output) {
        try (final var context = context()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("deployment", Map.of(
                    "dev.bpm-crafters.process-api.worker.deployment.enabled", "true")));
            context.register(ProcessEngineWorkerDeploymentAutoConfiguration.class);
            context.refresh();

            startLifecycle(context);

            assertThat(output.getAll().lines()).anyMatch(line -> line.contains(" WARN ")
                    && line.contains("Skipping process resource deployment because no DeploymentApi bean is available"));
            assertThat(context.getBean(ProcessApplicationLifecycle.class).getPhase()).isEqualTo(ProcessApplicationPhase.RUNNING);
        }
    }

    @Test
    void deploysWithAnApiConfiguredLaterAfterSubscriptionsAndBeforeInitialPull() {
        try (final var context = context()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("deployment", Map.of(
                    "dev.bpm-crafters.process-api.worker.deployment.enabled", "true",
                    "dev.bpm-crafters.process-api.worker.deployment.bpmn-resource-pattern",
                    "classpath:deployment-test.bpmn",
                    "dev.bpm-crafters.process-api.worker.deployment.dmn-resource-pattern",
                    "classpath*:deployment-test.dmn")));
            context.register(ProcessEngineWorkerDeploymentAutoConfiguration.class, LateDeploymentApiConfiguration.class);
            context.refresh();
            final var deployment = context.getBean(DeploymentApi.class);
            final var calls = inOrder(subscriptions, deployment);
            context.getBean(ProcessApplicationLifecycle.class).register(new ProcessApplicationLifecycleParticipant() {
                @Override
                public int getPhase() {
                    return ProcessApplicationPhase.SUBSCRIPTIONS_REGISTERED + 1;
                }

                @Override
                public void onPhase(final ProcessApplicationLifecycleContext phaseContext) {
                    calls.verify(subscriptions).subscribeForTask(any());
                    calls.verify(deployment).deploy(any());
                }
            });

            verifyNoInteractions(subscriptions, deployment);
            startLifecycle(context);
            startLifecycle(context);
            verifyNoMoreInteractions(subscriptions, deployment);
        }
    }

    private void startLifecycle(final AnnotationConfigApplicationContext context) {
        context.publishEvent(new ApplicationStartedEvent(new SpringApplication(), new String[0], context, Duration.ZERO));
    }

    private void ready(final AnnotationConfigApplicationContext context) {
        context.publishEvent(new ApplicationReadyEvent(new SpringApplication(), new String[0], context, Duration.ZERO));
    }

    private AnnotationConfigApplicationContext context() {
        return context(true, true);
    }

    private AnnotationConfigApplicationContext context(final boolean enabled, final boolean hasSubscriptionApi) {
        when(subscriptions.subscribeForTask(any())).thenReturn(CompletableFuture.completedFuture(null));
        final var context = new AnnotationConfigApplicationContext();
        if (!enabled) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                    "dev.bpm-crafters.process-api.worker.enabled", "false")));
        }
        if (hasSubscriptionApi) {
            context.registerBean(TaskSubscriptionApi.class, () -> subscriptions);
        }
        context.registerBean(ServiceTaskCompletionApi.class, () -> mock(ServiceTaskCompletionApi.class));
        context.registerBean(ObjectMapper.class, () -> new ObjectMapper());
        context.registerBean(TransactionTemplate.class, () -> mock(TransactionTemplate.class));
        context.register(ProcessApplicationLifecycleAutoConfiguration.class,
                ProcessEngineWorkerAutoConfiguration.class, ProcessEngineStarterRegistrar.class);
        context.registerBean(Worker.class);
        return context;
    }

    public static class Worker {
        @ProcessEngineWorker("configured-worker") public void work() {}
    }

    public static class LazyWorker {
        @ProcessEngineWorker("lazy-worker") public void work() {}
    }

    @Configuration(proxyBeanMethods = false)
    static class LateDeploymentApiConfiguration {
        @Bean
        DeploymentApi deploymentApi() {
            final var api = mock(DeploymentApi.class);
            when(api.deploy(any())).thenReturn(CompletableFuture.completedFuture(
                    new DeploymentInformation("deployment", null, null)));
            return api;
        }
    }
}
