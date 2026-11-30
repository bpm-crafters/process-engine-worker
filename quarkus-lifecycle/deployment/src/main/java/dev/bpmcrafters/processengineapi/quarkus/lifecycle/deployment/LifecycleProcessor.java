package dev.bpmcrafters.processengineapi.quarkus.lifecycle.deployment;

import dev.bpmcrafters.processengineapi.quarkus.lifecycle.LifecycleBeans;
import dev.bpmcrafters.processengineapi.quarkus.lifecycle.QuarkusProcessApplicationLifecycleDriver;
import dev.bpmcrafters.processengineapi.task.TaskSubscriptionApi;
import io.quarkus.arc.deployment.AdditionalBeanBuildItem;
import io.quarkus.arc.deployment.UnremovableBeanBuildItem;
import io.quarkus.deployment.annotations.BuildStep;
import io.quarkus.deployment.builditem.FeatureBuildItem;

class LifecycleProcessor {

    @BuildStep
    FeatureBuildItem feature() {
        return new FeatureBuildItem("process-engine-api-lifecycle");
    }

    @BuildStep
    AdditionalBeanBuildItem lifecycleBeans() {
        return AdditionalBeanBuildItem.builder()
            .addBeanClasses(LifecycleBeans.class, QuarkusProcessApplicationLifecycleDriver.class)
            .setUnremovable()
            .build();
    }

    @BuildStep
    UnremovableBeanBuildItem subscriptionClients() {
        return UnremovableBeanBuildItem.beanTypes(TaskSubscriptionApi.class);
    }
}
