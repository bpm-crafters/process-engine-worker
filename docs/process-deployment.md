---
title: Process Deployment
---

Process Deployment supports deployments of process resources like BPMN and DMN files to the Process Engine.
It is built on top of Process Engine API and supports startup deployment in Spring Boot and Quarkus.

## Spring Boot

Add the Process Engine Worker dependency to your projects classpath and you are ready to go. In Maven add the following to your `pom.xml`:

```xml
<dependency>
  <groupId>dev.bpm-crafters.process-engine-worker</groupId>
  <artifactId>process-engine-worker-spring-boot-starter</artifactId>
  <version>${process-engine-worker.version}</version>
</dependency>
```

Enable auto-deployment to deploy matching BPMN and DMN resources to the process engine during startup.
The starter uses the adapter's `DeploymentApi` at the `SUBSCRIPTIONS_REGISTERED` lifecycle phase,
after the initial worker subscriptions are in place and before the adapter's initial pull and normal task delivery.
The lifecycle waits for deployment to complete before continuing.

You can configure the deployment by adding the following properties to your `application.properties` or `application.yml`:

```yaml
dev:
  bpm-crafters:
    process-api:
      worker:
        deployment:
          enabled: true # Enable or disable the deployment
          bpmnResourcePattern: "classpath*:/**/*.bpmn"
          dmnResourcePattern: "classpath*:/**/*.dmn"
```

Auto-deployment requires an adapter that drives the lifecycle and provides a `DeploymentApi` bean.
If auto-deployment is enabled and no `DeploymentApi` bean is available at `SUBSCRIPTIONS_REGISTERED`, the starter logs a warning and startup continues without deployment.

## Quarkus

Startup deployment is disabled by default. Supply a CDI `DeploymentApi` bean and set `dev.bpm-crafters.process-api.worker.deployment.enabled=true`.

When the [Quarkus lifecycle bridge](https://github.com/bpm-crafters/process-engine-api-lifecycle-quarkus/blob/develop/docs/quarkus-bridge.md)
starts the lifecycle, startup deployment completes before normal delivery begins.
To deploy without starting the lifecycle, keep the worker extension on the classpath, supply a `DeploymentApi` bean, and do not expose an unqualified `TaskSubscriptionApi` CDI bean.
Setting `dev.bpm-crafters.process-api.worker.register-process-workers=false` disables worker registration, not lifecycle startup.
No subscription or completion client is needed for deployment alone.

Add the Process Engine Worker dependency to your projects classpath and you are ready to go. In Maven add the following to your `pom.xml`:

```xml
<dependency>
  <groupId>dev.bpm-crafters.process-engine-worker</groupId>
  <artifactId>process-engine-worker-quarkus</artifactId>
  <version>${process-engine-worker.version}</version>
</dependency>
```

Provide a `DeploymentApi` bean manually or use the process-engine-api quarkus extension adapter for your engine.
The bpmn and dmn files should be placed for deployment on the classpath like e.g. the `src/main/resources/**` folders

You can configure the deployment by adding the following properties to your `application.properties` or `application.yml`:

```yaml
dev:
  bpm-crafters:
    process-api:
      worker:
        deployment:
          enabled: true # Enable or disable the deployment
          deployment-timeout-in-seconds: 30
          bpmn-resource-pattern: "classpath*:/**/*.bpmn"
          dmn-resource-pattern: "classpath*:/**/*.dmn"
```

For manual deployment, inject
`dev.bpmcrafters.processengine.worker.quarkus.deploymentresource.ProcessDeployment`
and call `deployResources()`.

**Note:** Deployment resources are fixed in quarkus at build time. You have to rebuild the application to deploy changes in bpmn, dmn, ... .
