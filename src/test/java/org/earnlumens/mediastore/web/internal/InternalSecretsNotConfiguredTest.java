package org.earnlumens.mediastore.web.internal;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.springframework.test.json.JsonCompareMode.STRICT;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The internal routes admin-api calls fail closed while their secret is blank
 * or still the placeholder: presenting that same value does not open them
 * (OBS-I18D8-NB-04).
 */
@SpringBootTest(properties = {
        "mediastore.internal.adminSecret=",
        "mediastore.internal.planSecret=",
        "mediastore.internal.tenantCacheSecret=CHANGE_ME_IN_ENV"
})
@ActiveProfiles("test")
class InternalSecretsNotConfiguredTest {

    @Autowired private WebApplicationContext context;
    @Autowired private FilterChainProxy springSecurityFilterChain;

    @Test
    void everyRouteIsDisabled_whateverSecretIsPresented() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).addFilters(springSecurityFilterChain).build();

        for (String presented : new String[]{"", "CHANGE_ME_IN_ENV"}) {
            mockMvc.perform(get("/api/internal/moderation/cases").param("tenantId", "acme")
                            .header("X-Internal-Secret", presented))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(content().json("{\"error\":\"internal_moderation_disabled\"}", STRICT));
            mockMvc.perform(json(post("/api/internal/plan/order-status"),
                            "{\"tenantId\":\"acme\",\"ownerOauthUserId\":\"o\",\"orderId\":\"x\"}")
                            .header("X-Plan-Secret", presented))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(content().json("{\"error\":\"plan_purchase_disabled\"}", STRICT));
            mockMvc.perform(json(post("/api/internal/tenant-cache/invalidate"), "{\"subdomain\":\"acme\"}")
                            .header("X-Internal-Secret", presented))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(content().json("{\"error\":\"tenant_cache_invalidation_disabled\"}", STRICT));
        }
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String body) {
        return request.contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
