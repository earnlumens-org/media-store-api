package org.earnlumens.mediastore.web.health;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class HealthCheckControllerTest {

    @Autowired
    private HealthCheckController healthCheckController;

    @Test
    void getPublicContent_ShouldReturnGenericMessage() {
        // When
        String result = healthCheckController.getPublicContent();

        // Then
        assertNotNull(result);
        assertEquals("XX days for reset", result);
    }
}
