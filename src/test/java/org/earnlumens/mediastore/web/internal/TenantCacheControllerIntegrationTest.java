package org.earnlumens.mediastore.web.internal;

import org.bson.Document;
import org.earnlumens.mediastore.infrastructure.tenant.read.TenantConfigService;
import org.earnlumens.mediastore.infrastructure.tenant.read.TenantReadModel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.http.MediaType;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.json.JsonCompareMode.STRICT;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP contract of the cache invalidation that admin-api calls after every
 * tenant mutation (OBS-I18D8-NB-04). Full application context against an
 * ephemeral mongod; what is asserted is the effect on the real cache.
 */
@SpringBootTest
@ActiveProfiles("test")
class TenantCacheControllerIntegrationTest {

    private static final String PATH = "/api/internal/tenant-cache/invalidate";
    private static final String SECRET = "test-tenant-cache-secret";

    @Autowired private WebApplicationContext context;
    @Autowired private FilterChainProxy springSecurityFilterChain;
    @Autowired private MongoTemplate mongoTemplate;
    @Autowired private TenantConfigService tenants;

    private MockMvc mockMvc;
    private String acme;
    private String globex;

    @BeforeEach
    void twoCachedTenantsWhoseDocumentsHaveChanged() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).addFilters(springSecurityFilterChain).build();
        String run = UUID.randomUUID().toString().substring(0, 8);
        acme = "acme-" + run;
        globex = "globex-" + run;
        for (String subdomain : new String[]{acme, globex}) {
            mongoTemplate.getCollection("tenants").insertOne(
                    new Document("subdomain", subdomain).append("title", "before").append("status", "ACTIVE"));
            assertThat(title(subdomain)).isEqualTo("before");
            mongoTemplate.getCollection("tenants").updateOne(new Document("subdomain", subdomain),
                    new Document("$set", new Document("title", "after")));
            assertThat(title(subdomain)).as("still cached").isEqualTo("before");
        }
    }

    @Test
    void invalidate_dropsTheEntryOfThatTenant_andNoOther() throws Exception {
        mockMvc.perform(invalidate("{\"subdomain\":\"" + acme + "\"}").header("X-Internal-Secret", SECRET))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(content().json("{\"status\":\"invalidated\",\"subdomain\":\"%s\"}".formatted(acme), STRICT));

        assertThat(title(acme)).isEqualTo("after");
        assertThat(title(globex)).isEqualTo("before");
    }

    @Test
    void withoutTheSecret_itIsRefused_withoutEchoingTheTenant() throws Exception {
        for (String secret : new String[]{null, "", "wrong", "test-plan-secret"}) {
            MockHttpServletRequestBuilder request = invalidate("{\"subdomain\":\"" + acme + "\"}");
            if (secret != null) request.header("X-Internal-Secret", secret);
            mockMvc.perform(request)
                    .andExpect(status().isForbidden())
                    .andExpect(content().json("{\"error\":\"forbidden\"}", STRICT));
        }
        assertThat(title(acme)).isEqualTo("before");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"subdomain\":\"\"}", "{\"subdomain\":\"ACME\"}", "{\"subdomain\":\"a.b\"}",
            "{\"subdomain\":\"-acme\"}", "{\"subdomain\":", ""})
    void aSubdomainOutsideTheCharset_isABadRequest(String body) throws Exception {
        mockMvc.perform(invalidate(body).header("X-Internal-Secret", SECRET)).andExpect(status().isBadRequest());
    }

    private static MockHttpServletRequestBuilder invalidate(String body) {
        return post(PATH).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private String title(String subdomain) {
        return tenants.findBySubdomain(subdomain).map(TenantReadModel::getTitle).orElseThrow();
    }
}
