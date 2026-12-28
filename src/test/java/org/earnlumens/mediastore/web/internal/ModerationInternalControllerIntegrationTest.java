package org.earnlumens.mediastore.web.internal;

import org.bson.Document;
import org.bson.types.ObjectId;
import org.earnlumens.mediastore.domain.media.model.Collection;
import org.earnlumens.mediastore.domain.media.model.CollectionItem;
import org.earnlumens.mediastore.domain.media.model.CollectionStatus;
import org.earnlumens.mediastore.domain.media.model.CollectionType;
import org.earnlumens.mediastore.domain.media.model.Entitlement;
import org.earnlumens.mediastore.domain.media.model.EntitlementStatus;
import org.earnlumens.mediastore.domain.media.model.Entry;
import org.earnlumens.mediastore.domain.media.model.EntryStatus;
import org.earnlumens.mediastore.domain.media.model.EntryType;
import org.earnlumens.mediastore.domain.media.model.GrantType;
import org.earnlumens.mediastore.domain.media.model.MediaVisibility;
import org.earnlumens.mediastore.domain.media.model.PendingVersion;
import org.earnlumens.mediastore.domain.media.model.TargetType;
import org.earnlumens.mediastore.domain.media.repository.CollectionRepository;
import org.earnlumens.mediastore.domain.media.repository.EntitlementRepository;
import org.earnlumens.mediastore.domain.media.repository.EntryRepository;
import org.earnlumens.mediastore.domain.user.model.User;
import org.earnlumens.mediastore.infrastructure.security.jwt.JwtUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.context.WebApplicationContext;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.json.JsonCompareMode.STRICT;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP contract of the moderation surface that admin-api consumes
 * (OBS-I18D8-NB-04): authorization, tenant isolation, status codes and the exact
 * JSON of non-empty answers.
 *
 * <p>Full application context against an ephemeral mongod: security filter
 * chain, controller, services, mapping and repositories are the real ones. The
 * request bodies are those admin-api's {@code MediaStoreModerationClient} sends.
 */
@SpringBootTest
@ActiveProfiles("test")
class ModerationInternalControllerIntegrationTest {

    private static final String BASE = "/api/internal/moderation";
    /** application-test.properties: the admin secret defaults to the tenant-cache trust pair. */
    private static final String SECRET = "test-tenant-cache-secret";
    private static final Instant CREATED = Instant.parse("2026-11-03T14:05:06.789Z");
    private static final Instant RESOLVED = Instant.parse("2026-11-04T08:00:00Z");

    @Autowired private WebApplicationContext context;
    @Autowired private FilterChainProxy springSecurityFilterChain;
    @Autowired private MongoTemplate mongoTemplate;
    @Autowired private EntryRepository entryRepository;
    @Autowired private CollectionRepository collectionRepository;
    @Autowired private EntitlementRepository entitlementRepository;
    @Autowired private JwtUtils jwtUtils;

    private MockMvc mockMvc;
    private String acme;
    private String globex;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).addFilters(springSecurityFilterChain).build();
        String run = UUID.randomUUID().toString().substring(0, 8);
        acme = "acme-" + run;
        globex = "globex-" + run;
    }

    // ─── Authorization ───────────────────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = {"", "wrong", "test-moderation-secret", "test-tenant-cache-secret "})
    void anyOtherSecret_isRefused_andNothingIsWritten(String presented) throws Exception {
        String entryId = entry(acme, EntryStatus.IN_REVIEW).getId();

        mockMvc.perform(action("/entries/" + entryId + "/approve", acme, null).header("X-Internal-Secret", presented))
                .andExpect(status().isForbidden())
                .andExpect(content().json("{\"error\":\"forbidden\"}", STRICT));
        mockMvc.perform(get(BASE + "/cases").param("tenantId", acme).header("X-Internal-Secret", presented))
                .andExpect(status().isForbidden());

        assertThat(stored(acme, entryId).getStatus()).isEqualTo(EntryStatus.IN_REVIEW);
    }

    /** The route is open to the filter chain; a signed-in user does not get through it. */
    @Test
    void aUserSession_doesNotReplaceTheSecret() throws Exception {
        User user = new User();
        user.setOauthUserId("nb04-user");
        user.setUsername("nb04-user");
        user.setDisplayName("nb04-user");
        user.setOauthProvider("x");

        mockMvc.perform(get(BASE + "/cases").param("tenantId", acme)
                        .header("Authorization", "Bearer " + jwtUtils.generateJwtToken(user)))
                .andExpect(status().isForbidden())
                .andExpect(content().json("{\"error\":\"forbidden\"}", STRICT));
    }

    // ─── Cases and disputes: non-empty JSON ──────────────────────

    @Test
    void cases_returnsEveryField_newestFirst_andOnlyOfTheRequestedTenant() throws Exception {
        String open = moderationCase(acme, "PREVENTIVE", CREATED.plus(1, ChronoUnit.DAYS), null, null);
        String resolved = moderationCase(acme, "TAKEDOWN", CREATED, RESOLVED, "REINSTATED");
        moderationCase(globex, "TAKEDOWN", CREATED, null, null);

        perform(get(BASE + "/cases").param("tenantId", acme).param("limit", "100"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(content().json("""
                        [
                          {"id":"%s","tenantId":"%s","kind":"PREVENTIVE","entryIds":["e-1","e-2"],"collectionIds":["c-1"],
                           "reason":"Denuncia: «música» sin licencia","actor":"mod","createdAt":"%s",
                           "resolvedAt":null,"resolution":null},
                          {"id":"%s","tenantId":"%s","kind":"TAKEDOWN","entryIds":["e-1","e-2"],"collectionIds":["c-1"],
                           "reason":"Denuncia: «música» sin licencia","actor":"mod","createdAt":"%s",
                           "resolvedAt":"%s","resolution":"REINSTATED"}
                        ]""".formatted(open, acme, iso(CREATED.plus(1, ChronoUnit.DAYS)),
                        resolved, acme, iso(CREATED), iso(RESOLVED)), STRICT));
    }

    @Test
    void cases_limitIsClamped_andAnEmptyTenantGetsAnEmptyArray() throws Exception {
        moderationCase(acme, "TAKEDOWN", CREATED, null, null);
        moderationCase(acme, "TAKEDOWN", CREATED.plus(1, ChronoUnit.HOURS), null, null);

        perform(get(BASE + "/cases").param("tenantId", acme).param("limit", "0"))
                .andExpect(status().isOk()).andExpect(jsonPath("$", hasSize(1)));
        perform(get(BASE + "/cases").param("tenantId", acme))
                .andExpect(status().isOk()).andExpect(jsonPath("$", hasSize(2)));
        perform(get(BASE + "/cases").param("tenantId", globex))
                .andExpect(status().isOk()).andExpect(content().json("[]", STRICT));
    }

    @Test
    void disputes_returnsEveryField_andOnlyWithinTheRequestedTenant() throws Exception {
        String caseId = moderationCase(acme, "TAKEDOWN", CREATED, null, null);
        ObjectId dispute = new ObjectId();
        mongoTemplate.getCollection("disputes").insertOne(new Document("_id", dispute)
                .append("tenantId", acme).append("moderationCaseId", caseId)
                .append("entitlementId", "ent-1-" + acme).append("orderId", "ord-1").append("userId", "buyer-1")
                .append("entryId", "e-1").append("affectedEntryIds", List.of("e-1", "e-2"))
                .append("reason", "copyright").append("status", "RESOLVED")
                .append("createdAt", Date.from(CREATED)).append("resolvedAt", Date.from(RESOLVED))
                .append("resolvedBy", "mod"));

        perform(get(BASE + "/cases/" + caseId + "/disputes").param("tenantId", acme))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        [{"id":"%s","moderationCaseId":"%s","entitlementId":"ent-1-%s","orderId":"ord-1",
                          "userId":"buyer-1","entryId":"e-1","affectedEntryIds":["e-1","e-2"],"collectionId":null,
                          "reason":"copyright","status":"RESOLVED","createdAt":"%s","resolvedAt":"%s","resolvedBy":"mod"}]
                        """.formatted(dispute.toHexString(), caseId, acme, iso(CREATED), iso(RESOLVED)), STRICT));
        perform(get(BASE + "/cases/" + caseId + "/disputes").param("tenantId", globex))
                .andExpect(status().isOk()).andExpect(content().json("[]", STRICT));
    }

    // ─── Actions ─────────────────────────────────────────────────

    @Test
    void approve_answersTheEntryState_andASecondApprovalIsAConflict() throws Exception {
        String entryId = entry(acme, EntryStatus.IN_REVIEW).getId();

        act("/entries/" + entryId + "/approve", acme, null)
                .andExpect(status().isOk())
                .andExpect(content().json(entryJson(entryId, "APPROVED", null, false, null, false, 1, null), STRICT));
        act("/entries/" + entryId + "/approve", acme, null)
                .andExpect(status().isConflict())
                .andExpect(content().json("{\"error\":\"Entry is not in IN_REVIEW status\"}", STRICT));
    }

    @Test
    void reject_needsAJustification_andReturnsItAsFeedback() throws Exception {
        String entryId = entry(acme, EntryStatus.IN_REVIEW).getId();

        act("/entries/" + entryId + "/reject", acme, null)
                .andExpect(status().isBadRequest())
                .andExpect(content().json("{\"error\":\"Justification is required\"}", STRICT));
        act("/entries/" + entryId + "/reject", acme, "Portada \\\"engañosa\\\" ✗")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.moderationFeedback").value("Portada \"engañosa\" ✗"));
    }

    @Test
    void takedown_opensACaseWithItsDispute_andReinstateClosesIt() throws Exception {
        String entryId = entry(acme, EntryStatus.PUBLISHED).getId();
        String entitlementId = purchase(acme, TargetType.ENTRY, entryId);

        act("/entries/" + entryId + "/takedown", acme, "copyright")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tenantId").value(acme))
                .andExpect(jsonPath("$.kind").value("TAKEDOWN"))
                .andExpect(jsonPath("$.entryIds[0]").value(entryId))
                .andExpect(jsonPath("$.reason").value("copyright"))
                .andExpect(jsonPath("$.actor").value("mod"))
                .andExpect(jsonPath("$.createdAt").isString());
        String caseId = stored(acme, entryId).getModerationBlock().getCaseId();

        perform(get(BASE + "/cases/" + caseId + "/disputes").param("tenantId", acme))
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].entitlementId").value(entitlementId))
                .andExpect(jsonPath("$[0].status").value("OPEN"));

        act("/entries/" + entryId + "/reinstate", acme, null)
                .andExpect(status().isOk())
                .andExpect(content().json(entryJson(entryId, "PUBLISHED", null, false, null, false, 1, null), STRICT));
        perform(get(BASE + "/cases").param("tenantId", acme))
                .andExpect(jsonPath("$[0].id").value(caseId))
                .andExpect(jsonPath("$[0].resolution").value("REINSTATED"))
                .andExpect(jsonPath("$[0].resolvedAt").isString());
    }

    @Test
    void pendingVersion_approveProjectsTheEdit_andRejectDiscardsIt() throws Exception {
        String approved = entryWithPendingEdit(acme);
        String rejected = entryWithPendingEdit(acme);

        act("/entries/" + approved + "/pending-version/approve", acme, null)
                .andExpect(status().isOk())
                .andExpect(content().json(entryJson(approved, "PUBLISHED", null, false, null, false, 2, null), STRICT));
        act("/entries/" + rejected + "/pending-version/reject", acme, "no")
                .andExpect(status().isOk())
                .andExpect(content().json(entryJson(rejected, "PUBLISHED", null, false, null, false, 1, "no"), STRICT));

        assertThat(stored(acme, approved).getTitle()).isEqualTo("edited title");
        assertThat(stored(acme, rejected).getTitle()).isEqualTo("live title");
    }

    @Test
    void collection_takedownAndReinstate() throws Exception {
        Collection collection = new Collection();
        collection.setTenantId(acme);
        collection.setUserId("creator");
        collection.setTitle("bundle");
        collection.setCollectionType(CollectionType.BUNDLE);
        collection.setStatus(CollectionStatus.PUBLISHED);
        collection.setVisibility(MediaVisibility.PUBLIC);
        collection.setItems(List.of(new CollectionItem("e-1", 0, LocalDateTime.now().minusDays(2))));
        String id = collectionRepository.save(collection).getId();

        act("/collections/" + id + "/takedown", acme, "copyright")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.collectionIds[0]").value(id))
                .andExpect(jsonPath("$.entryIds", hasSize(0)));
        act("/collections/" + id + "/reinstate", acme, null)
                .andExpect(status().isOk())
                .andExpect(content().json("{\"id\":\"%s\",\"status\":\"PUBLISHED\",\"blocked\":false}".formatted(id), STRICT));
    }

    /** The id exists, in another tenant: every action answers as if it did not, and leaves it as it was. */
    @ParameterizedTest
    @ValueSource(strings = {"approve", "reject", "takedown", "reinstate",
            "pending-version/approve", "pending-version/reject"})
    void anEntryOfAnotherTenant_isNotFound_andIsNotTouched(String action) throws Exception {
        Entry foreign = entry(acme, EntryStatus.IN_REVIEW);

        act("/entries/" + foreign.getId() + "/" + action, globex, "reason")
                .andExpect(status().isBadRequest())
                .andExpect(content().json("{\"error\":\"Entry not found\"}", STRICT));

        Entry after = stored(acme, foreign.getId());
        assertThat(after.getStatus()).isEqualTo(EntryStatus.IN_REVIEW);
        assertThat(after.isBlocked()).isFalse();
    }

    // ─── Request validation ──────────────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"actor\":\"mod\"}",
            "{\"tenantId\":\"\",\"actor\":\"mod\"}",
            "{\"tenantId\":\"ACME\",\"actor\":\"mod\"}",
            "{\"tenantId\":\"acme/../x\",\"actor\":\"mod\"}",
            "{\"tenantId\":\"acme\"}",
            "{\"tenantId\":\"acme\",\"actor\":",
            ""})
    void aMalformedBody_isABadRequest(String body) throws Exception {
        String entryId = entry(acme, EntryStatus.IN_REVIEW).getId();

        // An unknown entry is a 400 too: the resolved exception shows that the service was never called.
        perform(post(BASE + "/entries/" + entryId + "/approve").contentType(MediaType.APPLICATION_JSON)
                .content(body.replace("acme", acme)))
                .andExpect(status().isBadRequest())
                .andExpect(result -> assertThat(result.getResolvedException()).isInstanceOfAny(
                        MethodArgumentNotValidException.class, HttpMessageNotReadableException.class));

        assertThat(stored(acme, entryId).getStatus()).isEqualTo(EntryStatus.IN_REVIEW);
    }

    @Test
    void theTenantOfAReadIsMandatoryAndValidated() throws Exception {
        perform(get(BASE + "/cases")).andExpect(status().isBadRequest());
        perform(get(BASE + "/cases").param("tenantId", "_all")).andExpect(status().isBadRequest());
        perform(get(BASE + "/cases/any/disputes").param("tenantId", "A.B")).andExpect(status().isBadRequest());
    }

    /** Staggered deployments: a caller one version ahead may send a field this service does not know. */
    @Test
    void anUnknownRequestField_isIgnored() throws Exception {
        String entryId = entry(acme, EntryStatus.IN_REVIEW).getId();

        perform(post(BASE + "/entries/" + entryId + "/approve").contentType(MediaType.APPLICATION_JSON)
                .content("{\"tenantId\":\"%s\",\"actor\":\"mod\",\"futureField\":true}".formatted(acme)))
                .andExpect(status().isOk());
    }

    // ─── Fixtures ────────────────────────────────────────────────

    private ResultActions perform(MockHttpServletRequestBuilder request) throws Exception {
        return mockMvc.perform(request.header("X-Internal-Secret", SECRET));
    }

    private ResultActions act(String path, String tenantId, String justification) throws Exception {
        return perform(action(path, tenantId, justification));
    }

    private static MockHttpServletRequestBuilder action(String path, String tenantId, String justification) {
        String extra = justification == null ? "" : ",\"justification\":\"" + justification + "\"";
        return post(BASE + path).contentType(MediaType.APPLICATION_JSON)
                .content("{\"tenantId\":\"" + tenantId + "\",\"actor\":\"mod\"" + extra + "}");
    }

    private Entry entry(String tenantId, EntryStatus status) {
        Entry entry = new Entry();
        entry.setTenantId(tenantId);
        entry.setUserId("creator");
        entry.setTitle("live title");
        entry.setType(EntryType.IMAGE);
        entry.setStatus(status);
        entry.setVisibility(MediaVisibility.PUBLIC);
        entry.setPaid(true);
        entry.setPriceXlm(new BigDecimal("12.5"));
        return entryRepository.save(entry);
    }

    private String entryWithPendingEdit(String tenantId) {
        Entry entry = entry(tenantId, EntryStatus.PUBLISHED);
        PendingVersion edit = new PendingVersion();
        edit.setTitle("edited title");
        edit.setChangeSummary(List.of("TITLE"));
        edit.setSubmittedAt(LocalDateTime.now());
        entry.setPendingVersion(edit);
        return entryRepository.save(entry).getId();
    }

    private Entry stored(String tenantId, String entryId) {
        return entryRepository.findByTenantIdAndId(tenantId, entryId).orElseThrow();
    }

    private String purchase(String tenantId, TargetType type, String entryId) {
        Entitlement entitlement = new Entitlement();
        entitlement.setTenantId(tenantId);
        entitlement.setUserId("buyer-1");
        entitlement.setTargetType(type);
        entitlement.setEntryId(entryId);
        entitlement.setGrantType(GrantType.PURCHASE);
        entitlement.setOrderId("ord-" + UUID.randomUUID());
        entitlement.setStatus(EntitlementStatus.ACTIVE);
        entitlement.setGrantedAt(LocalDateTime.now().minusDays(1));
        return entitlementRepository.save(entitlement).getId();
    }

    private String moderationCase(String tenantId, String kind, Instant createdAt, Instant resolvedAt, String resolution) {
        ObjectId id = new ObjectId();
        Document stored = new Document("_id", id).append("tenantId", tenantId).append("kind", kind)
                .append("entryIds", List.of("e-1", "e-2")).append("collectionIds", List.of("c-1"))
                .append("reason", "Denuncia: «música» sin licencia").append("actor", "mod")
                .append("createdAt", Date.from(createdAt));
        if (resolvedAt != null) {
            stored.append("resolvedAt", Date.from(resolvedAt)).append("resolution", resolution);
        }
        mongoTemplate.getCollection("moderation_cases").insertOne(stored);
        return id.toHexString();
    }

    /** Dates are stored as instants, read as local date-times of the JVM and written in ISO form. */
    private static String iso(Instant instant) {
        return DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(LocalDateTime.ofInstant(instant, ZoneId.systemDefault()));
    }

    private static String entryJson(String id, String status, String previousStatus, boolean blocked, String caseId,
                                    boolean hasPendingVersion, int currentVersion, String feedback) {
        return """
                {"id":%s,"status":%s,"previousStatus":%s,"blocked":%s,"caseId":%s,"hasPendingVersion":%s,
                 "currentVersion":%d,"moderationFeedback":%s}""".formatted(quoted(id), quoted(status),
                quoted(previousStatus), blocked, quoted(caseId), hasPendingVersion, currentVersion, quoted(feedback));
    }

    private static String quoted(String value) {
        return value == null ? "null" : "\"" + value + "\"";
    }
}
