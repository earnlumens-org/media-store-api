package org.earnlumens.mediastore;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Starts the real application with scheduling switched on (as in production)
 * and checks that its {@code @Scheduled} methods are discovered and registered.
 */
@SpringBootTest(properties = "mediastore.scheduling.enabled=true")
@ActiveProfiles("test")
class SchedulingEnabledContextTest {

    @Autowired
    private ScheduledAnnotationBeanPostProcessor scheduledAnnotationProcessor;

    @Test
    void theApplicationRegistersItsScheduledTasks() {
        assertThat(scheduledAnnotationProcessor.getScheduledTasks()).isNotEmpty();
    }
}
