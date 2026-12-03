package org.earnlumens.mediastore.web.auth;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import de.flapdoodle.embed.mongo.commands.ServerAddress;
import de.flapdoodle.embed.mongo.distribution.Version;
import de.flapdoodle.embed.mongo.transitions.Mongod;
import de.flapdoodle.embed.mongo.transitions.RunningMongodProcess;
import de.flapdoodle.reverse.TransitionWalker;
import jakarta.servlet.Filter;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.bson.Document;
import org.earnlumens.mediastore.application.auth.AuthService;
import org.earnlumens.mediastore.application.auth.RefreshTokenRotationService;
import org.earnlumens.mediastore.application.user.UserService;
import org.earnlumens.mediastore.domain.user.model.User;
import org.earnlumens.mediastore.infrastructure.config.CoreIndexMigration;
import org.earnlumens.mediastore.infrastructure.persistence.auth.adapter.RefreshTokenFamilyRepositoryImpl;
import org.earnlumens.mediastore.infrastructure.security.jwt.JwtUtils;
import org.earnlumens.mediastore.infrastructure.tenant.TenantContext;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * End-to-end refresh-token rotation (docs/AUTH.md §"Rotation"): real
 * {@link AuthController}, {@link JwtUtils}, rotation service and Mongo adapter
 * against an embedded mongod. Only the OAuth/user lookups are mocked.
 */
class RefreshTokenRotationIntegrationTest {

    private static final String COOKIE = "_rFTo";
    private static final String TENANT_HEADER = "X-Test-Tenant";
    private static final String USER_ID = "oauth-user-1";

    private static TransitionWalker.ReachedState<RunningMongodProcess> mongod;
    private static MongoClient client;

    private MongoTemplate template;
    private JwtUtils jwtUtils;
    private MutableClock clock;
    private RefreshTokenRotationService rotation;
    private MockMvc mockMvc;

    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        MutableClock(Instant start) {
            this.now = new AtomicReference<>(start);
        }

        void advance(Duration d) {
            now.updateAndGet(i -> i.plus(d));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }

    @BeforeAll
    static void startMongod() {
        mongod = Mongod.instance().start(Version.Main.V7_0);
        ServerAddress address = mongod.current().getServerAddress();
        client = MongoClients.create("mongodb://" + address.getHost() + ":" + address.getPort());
    }

    @AfterAll
    static void stopMongod() {
        if (client != null) client.close();
        if (mongod != null) mongod.close();
    }

    @BeforeEach
    void setUp() {
        template = new MongoTemplate(client, "rtr_" + UUID.randomUUID().toString().replace("-", ""));
        new CoreIndexMigration(template).run(null);

        jwtUtils = new JwtUtils();
        byte[] key = new byte[48];
        new SecureRandom().nextBytes(key);
        ReflectionTestUtils.setField(jwtUtils, "jwtSecret", Base64.getEncoder().encodeToString(key));
        ReflectionTestUtils.setField(jwtUtils, "jwtExpirationMs", 780_000);
        ReflectionTestUtils.setField(jwtUtils, "jwtRefreshExpirationMs", 1_814_400_000);

        clock = new MutableClock(Instant.now());
        buildController(true);
    }

    @AfterEach
    void tearDown() {
        template.getDb().drop();
        TenantContext.clear();
    }

    private void buildController(boolean rotationEnabled) {
        rotation = new RefreshTokenRotationService(new RefreshTokenFamilyRepositoryImpl(template), rotationEnabled, clock);

        User user = new User();
        user.setOauthUserId(USER_ID);
        user.setUsername("alice");
        user.setDisplayName("Alice");
        user.setOauthProvider("x");
        AuthService authService = mock(AuthService.class);
        when(authService.findUserByTempUUID(anyString())).thenReturn(Optional.of(user));
        UserService userService = mock(UserService.class);
        when(userService.findByOauthUserId(any())).thenReturn(Optional.of(user));

        AuthController controller = new AuthController(jwtUtils, authService, userService, rotation);
        ReflectionTestUtils.setField(controller, "cookieDomain", "");
        ReflectionTestUtils.setField(controller, "cookieSecure", false);
        ReflectionTestUtils.setField(controller, "cookieName", COOKIE);
        ReflectionTestUtils.setField(controller, "cookieExpirationMs", 1_814_400_000);

        // Stand-in for TenantFilter: tenant comes from the (simulated) host.
        Filter tenantFilter = (req, res, chain) -> {
            TenantContext.set(((HttpServletRequest) req).getHeader(TENANT_HEADER));
            try {
                chain.doFilter(req, res);
            } finally {
                TenantContext.clear();
            }
        };
        mockMvc = MockMvcBuilders.standaloneSetup(controller).addFilters(tenantFilter).build();
    }

    // ─── helpers ─────────────────────────────────────────────────────────

    private String login(String tenant) throws Exception {
        MockHttpServletResponse res = mockMvc.perform(post("/api/auth/session")
                        .header(TENANT_HEADER, tenant)
                        .header("UUID", UUID.randomUUID().toString()))
                .andReturn().getResponse();
        assertThat(res.getStatus()).isEqualTo(200);
        return cookieValue(res);
    }

    private MockHttpServletResponse refresh(String tenant, String cookie) throws Exception {
        return mockMvc.perform(post("/api/auth/refresh")
                        .header(TENANT_HEADER, tenant)
                        .cookie(new Cookie(COOKIE, cookie)))
                .andReturn().getResponse();
    }

    private MockHttpServletResponse logout(String tenant, String cookie) throws Exception {
        return mockMvc.perform(post("/api/auth/logout")
                        .header(TENANT_HEADER, tenant)
                        .cookie(new Cookie(COOKIE, cookie)))
                .andReturn().getResponse();
    }

    /** Value of the {@code _rFTo} Set-Cookie, or {@code null} if the response sets none. */
    private static String cookieValue(MockHttpServletResponse res) {
        String header = res.getHeader("Set-Cookie");
        if (header == null) return null;
        assertThat(header).startsWith(COOKIE + "=").doesNotContain("Domain=");
        return header.substring(COOKIE.length() + 1, header.indexOf(';'));
    }

    private static boolean clearsCookie(MockHttpServletResponse res) {
        String header = res.getHeader("Set-Cookie");
        return header != null && header.startsWith(COOKIE + "=;") && header.contains("Max-Age=0");
    }

    private Claims claims(String token) {
        return jwtUtils.getAllClaimsFromToken(token);
    }

    private Document familyDoc(String token) {
        return familyDocById(jwtUtils.getFamilyIdFromClaims(claims(token)));
    }

    private Document familyDocById(String familyId) {
        return template.findById(familyId, Document.class, RefreshTokenFamilyRepositoryImpl.COLLECTION);
    }

    private boolean usableForMedia(String tenant, String token) {
        Claims c = claims(token);
        return rotation.isUsable(tenant, c.getSubject(), jwtUtils.getFamilyIdFromClaims(c), c.getId(), token);
    }

    // ─── 1) normal rotation ──────────────────────────────────────────────

    @Test
    void normalRotation_everyRefreshIssuesANewTokenOfTheSameFamily() throws Exception {
        String c0 = login("acme");
        Claims k0 = claims(c0);
        assertThat(jwtUtils.getFamilyIdFromClaims(k0)).isNotBlank();

        MockHttpServletResponse r1 = refresh("acme", c0);
        assertThat(r1.getStatus()).isEqualTo(200);
        assertThat(r1.getContentAsString()).contains("accessToken");
        String c1 = cookieValue(r1);
        assertThat(c1).isNotNull().isNotEqualTo(c0);

        clock.advance(Duration.ofMinutes(13));
        String c2 = cookieValue(refresh("acme", c1));
        assertThat(c2).isNotNull().isNotEqualTo(c1);

        Claims k2 = claims(c2);
        assertThat(jwtUtils.getFamilyIdFromClaims(k2)).isEqualTo(jwtUtils.getFamilyIdFromClaims(k0));
        assertThat(k2.getId()).isNotEqualTo(k0.getId()).isNotEqualTo(claims(c1).getId());
        // Rotation never extends the session: absolute expiry is preserved.
        assertThat(k2.getExpiration()).isEqualTo(k0.getExpiration());
        assertThat(r1.getHeader("Set-Cookie")).contains("HttpOnly").contains("SameSite=Strict");

        Document doc = familyDoc(c2);
        assertThat(doc.getString("currentJti")).isEqualTo(k2.getId());
        assertThat(doc.getBoolean("revoked")).isFalse();
        assertThat(doc.getDate("expiresAt")).isEqualTo(k0.getExpiration());
        assertThat(usableForMedia("acme", c2)).isTrue();
        assertThat(usableForMedia("acme", c0)).isFalse();
    }

    // ─── 2) reuse → whole family revoked ─────────────────────────────────

    @Test
    void reuseOfARotatedToken_revokesTheWholeFamily() throws Exception {
        String c0 = login("acme");
        String c1 = cookieValue(refresh("acme", c0));
        clock.advance(Duration.ofMinutes(1));
        String c2 = cookieValue(refresh("acme", c1));

        clock.advance(Duration.ofMinutes(1));
        MockHttpServletResponse replay = refresh("acme", c0);
        assertThat(replay.getStatus()).isEqualTo(401);
        assertThat(clearsCookie(replay)).isTrue();
        assertThat(replay.getContentAsString()).doesNotContain("accessToken");

        Document doc = familyDoc(c2);
        assertThat(doc.getBoolean("revoked")).isTrue();
        assertThat(doc.getString("revokedReason")).isEqualTo("reuse");

        // The legitimate holder's latest token is dead too — for refresh and for media.
        assertThat(refresh("acme", c2).getStatus()).isEqualTo(401);
        assertThat(usableForMedia("acme", c2)).isFalse();
    }

    @Test
    void reuseRightAfterTheGraceWindow_isDetected() throws Exception {
        String c0 = login("acme");
        String c1 = cookieValue(refresh("acme", c0));

        clock.advance(RefreshTokenRotationService.REUSE_GRACE.plusSeconds(1));
        assertThat(refresh("acme", c0).getStatus()).isEqualTo(401);
        assertThat(refresh("acme", c1).getStatus()).isEqualTo(401);
    }

    // ─── 3) concurrency inside the grace window ──────────────────────────

    @Test
    void concurrentRefreshesFromSeveralTabs_rotateOnce_noFalsePositive() throws Exception {
        String c0 = login("acme");
        int tabs = 8;
        ExecutorService pool = Executors.newFixedThreadPool(tabs);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<MockHttpServletResponse>> results = new ArrayList<>();
        for (int i = 0; i < tabs; i++) {
            results.add(pool.submit(() -> {
                start.await();
                return refresh("acme", c0);
            }));
        }
        start.countDown();

        List<String> newCookies = new ArrayList<>();
        for (Future<MockHttpServletResponse> f : results) {
            MockHttpServletResponse res = f.get();
            assertThat(res.getStatus()).isEqualTo(200);
            assertThat(res.getContentAsString()).contains("accessToken");
            String c = cookieValue(res);
            if (c != null) newCookies.add(c);
        }
        pool.shutdown();

        assertThat(newCookies).hasSize(1);
        String c1 = newCookies.get(0);
        assertThat(familyDoc(c1).getBoolean("revoked")).isFalse();
        assertThat(refresh("acme", c1).getStatus()).isEqualTo(200);
    }

    @Test
    void lateTabInsideGrace_getsAnAccessTokenWithoutANewCookie() throws Exception {
        String c0 = login("acme");
        String c1 = cookieValue(refresh("acme", c0));

        clock.advance(Duration.ofSeconds(5));
        MockHttpServletResponse late = refresh("acme", c0);
        assertThat(late.getStatus()).isEqualTo(200);
        assertThat(late.getContentAsString()).contains("accessToken");
        assertThat(late.getHeader("Set-Cookie")).isNull();
        assertThat(usableForMedia("acme", c0)).isTrue();

        assertThat(familyDoc(c1).getBoolean("revoked")).isFalse();
        assertThat(refresh("acme", c1).getStatus()).isEqualTo(200);
    }

    // ─── 4) legacy tokens (minted before rotation) ───────────────────────

    @Test
    void legacyToken_worksUntilItRotatesOnce_thenFallsUnderReuseDetection() throws Exception {
        User user = new User();
        user.setOauthUserId(USER_ID);
        user.setUsername("alice");
        String legacy = jwtUtils.generateRefreshToken(user, "acme");
        assertThat(jwtUtils.getFamilyIdFromClaims(claims(legacy))).isNull();
        assertThat(usableForMedia("acme", legacy)).isTrue();

        MockHttpServletResponse first = refresh("acme", legacy);
        assertThat(first.getStatus()).isEqualTo(200);
        String c1 = cookieValue(first);
        Claims k1 = claims(c1);
        assertThat(jwtUtils.getFamilyIdFromClaims(k1)).startsWith("legacy-");
        assertThat(k1.getExpiration()).isEqualTo(claims(legacy).getExpiration());
        // Only a hash of the legacy token is persisted.
        assertThat(familyDoc(c1).toJson()).doesNotContain(legacy);
        assertThat(usableForMedia("acme", legacy)).isTrue(); // still inside grace

        clock.advance(Duration.ofMinutes(1));
        assertThat(usableForMedia("acme", legacy)).isFalse();
        assertThat(refresh("acme", legacy).getStatus()).isEqualTo(401);
        assertThat(familyDoc(c1).getString("revokedReason")).isEqualTo("reuse");
        assertThat(refresh("acme", c1).getStatus()).isEqualTo(401);
    }

    // ─── 5) logout ───────────────────────────────────────────────────────

    @Test
    void logout_revokesTheFamilyServerSide() throws Exception {
        String c0 = login("acme");
        String c1 = cookieValue(refresh("acme", c0));

        MockHttpServletResponse out = logout("acme", c1);
        assertThat(out.getStatus()).isEqualTo(200);
        assertThat(clearsCookie(out)).isTrue();
        assertThat(familyDoc(c1).getString("revokedReason")).isEqualTo("logout");

        // A copy of the cookie kept by someone else is now worthless.
        assertThat(refresh("acme", c1).getStatus()).isEqualTo(401);
        assertThat(usableForMedia("acme", c1)).isFalse();
    }

    @Test
    void logout_withALegacyToken_preventsItsLaterUse() throws Exception {
        User user = new User();
        user.setOauthUserId(USER_ID);
        String legacy = jwtUtils.generateRefreshToken(user, "acme");

        assertThat(logout("acme", legacy).getStatus()).isEqualTo(200);

        assertThat(usableForMedia("acme", legacy)).isFalse();
        assertThat(refresh("acme", legacy).getStatus()).isEqualTo(401);
    }

    // ─── 6) tenant isolation ─────────────────────────────────────────────

    @Test
    void tokenOfOneTenant_isRefusedByAnother_withoutTouchingItsFamily() throws Exception {
        String acme = login("acme");
        String bob = login("bob");
        String acmeJti = claims(acme).getId();

        MockHttpServletResponse crossTenant = refresh("bob", acme);
        assertThat(crossTenant.getStatus()).isEqualTo(401);
        // A cross-tenant replay must not let one tenant's host DoS a session of another.
        assertThat(logout("bob", acme).getStatus()).isEqualTo(200);
        assertThat(familyDoc(acme).getBoolean("revoked")).isFalse();
        assertThat(familyDoc(acme).getString("currentJti")).isEqualTo(acmeJti);
        assertThat(usableForMedia("bob", acme)).isFalse();

        // Same user, separate families per tenant.
        assertThat(jwtUtils.getFamilyIdFromClaims(claims(bob))).isNotEqualTo(jwtUtils.getFamilyIdFromClaims(claims(acme)));
        assertThat(familyDoc(bob).getString("tenantId")).isEqualTo("bob");
        assertThat(refresh("acme", acme).getStatus()).isEqualTo(200);
        assertThat(refresh("bob", bob).getStatus()).isEqualTo(200);
    }

    // ─── rollback flag + storage ─────────────────────────────────────────

    @Test
    void rotationDisabled_behavesStatelesslyAsBefore() throws Exception {
        buildController(false);

        String c0 = login("acme");
        assertThat(jwtUtils.getFamilyIdFromClaims(claims(c0))).isNull();
        MockHttpServletResponse r = refresh("acme", c0);
        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(r.getHeader("Set-Cookie")).isNull();
        assertThat(refresh("acme", c0).getStatus()).isEqualTo(200);
        assertThat(template.getCollection(RefreshTokenFamilyRepositoryImpl.COLLECTION).countDocuments()).isZero();
    }

    @Test
    void familiesExpireThroughATtlIndexOnExpiresAt() {
        Document ttl = null;
        for (Document idx : template.getCollection(RefreshTokenFamilyRepositoryImpl.COLLECTION).listIndexes()) {
            if ("idx_rtf_expires_ttl".equals(idx.getString("name"))) ttl = idx;
        }
        assertThat(ttl).isNotNull();
        assertThat(ttl.get("key", Document.class)).isEqualTo(new Document("expiresAt", 1));
        assertThat(((Number) ttl.get("expireAfterSeconds")).longValue()).isZero();
    }
}
