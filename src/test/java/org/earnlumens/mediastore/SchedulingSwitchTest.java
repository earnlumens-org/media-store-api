package org.earnlumens.mediastore;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Regression guard for the scheduling switch: production does not define
 * {@code mediastore.scheduling.enabled}, so the absent case must keep the
 * {@code @Scheduled} infrastructure on.
 */
class SchedulingSwitchTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(MediaStoreApiApplication.SchedulingConfig.class);

    @Test
    void schedulingIsOnWhenThePropertyIsAbsent() {
        runner.run(context -> assertThat(context).hasSingleBean(ScheduledAnnotationBeanPostProcessor.class));
    }

    @Test
    void schedulingIsOnWhenThePropertyIsTrue() {
        runner.withPropertyValues("mediastore.scheduling.enabled=true")
                .run(context -> assertThat(context).hasSingleBean(ScheduledAnnotationBeanPostProcessor.class));
    }

    @Test
    void schedulingIsOffWhenThePropertyIsFalse() {
        runner.withPropertyValues("mediastore.scheduling.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(ScheduledAnnotationBeanPostProcessor.class));
    }
}
