package org.earnlumens.mediastore.web.internal;

import org.earnlumens.mediastore.application.payment.PaymentReconciliationWatchdog;
import org.earnlumens.mediastore.application.publishing.PublishingBlockScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The request with which Cloud Scheduler keeps the recovery of payments running
 * when nobody visits the platform, through the real security filters. The timers
 * of the test context are effectively off, so any run comes from the request.
 */
@SpringBootTest(properties = {"mediastore.internal.cleanupSecret=test-cleanup-secret",
        "mediastore.payments.watchdog-interval-ms=3600000", "mediastore.publishing.scheduler-interval-ms=3600000"})
@ActiveProfiles("test")
class PaymentRecoveryTriggerTest {

    private static final String PATH = "/api/internal/payments/reconcile";

    @Autowired private WebApplicationContext context;
    @Autowired private FilterChainProxy springSecurityFilterChain;
    @MockitoBean private PaymentReconciliationWatchdog watchdog;
    @MockitoBean private PublishingBlockScheduler publishing;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).addFilters(springSecurityFilterChain).build();
        clearInvocations(watchdog, publishing);
    }

    @Test
    void withTheSecret_recoversAndDeliversWithinTheRequest() throws Exception {
        mockMvc.perform(post(PATH).header("X-Cleanup-Secret", "test-cleanup-secret"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON));

        // Not run(), which does nothing if a timer took the lease first.
        verify(watchdog).runCycle();
        verify(publishing).runCycle();
    }

    @Test
    void withoutTheSecret_doesNothing() throws Exception {
        for (String secret : new String[]{null, "", "wrong"}) {
            MockHttpServletRequestBuilder request = post(PATH);
            if (secret != null) request.header("X-Cleanup-Secret", secret);
            mockMvc.perform(request).andExpect(status().isForbidden());
        }
        verifyNoInteractions(watchdog, publishing);
    }
}
