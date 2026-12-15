package org.earnlumens.mediastore.web.media;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.servlet.http.Cookie;
import org.earnlumens.mediastore.application.auth.RefreshTokenRotationService;
import org.earnlumens.mediastore.application.media.AccessDecision;
import org.earnlumens.mediastore.application.media.MediaEntitlementService;
import org.earnlumens.mediastore.application.media.MediaEntitlementService.RemoteCheck;
import org.earnlumens.mediastore.application.media.StreamAccessBasis;
import org.earnlumens.mediastore.application.media.StreamTokenService;
import org.earnlumens.mediastore.domain.media.dto.response.MediaEntitlementResponse;
import org.earnlumens.mediastore.infrastructure.security.jwt.AuthTokenFilter;
import org.earnlumens.mediastore.infrastructure.security.jwt.JwtUtils;
import org.earnlumens.mediastore.infrastructure.security.jwt.RefreshCookieAuthFilter;
import org.earnlumens.mediastore.infrastructure.tenant.TenantResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class MediaStreamTokenControllerTest {

    private static final String COOKIE_NAME = "_rFTo_test";
    private static final String USER_ID = "buyer-oauth-123";
    private static final String ENTRY_ID = "a1b2c3d4e5f60718293a4b5c";
    private static final String TENANT_ID = "750";
    private static final Instant FIXED_NOW = Instant.ofEpochSecond(1_796_000_000L);

    private MockMvc mockMvc;
    private JwtUtils jwtUtils;
    private TenantResolver tenantResolver;
    private MediaEntitlementService mediaEntitlementService;
    private RefreshTokenRotationService rotationService;
    private StreamTokenService streamTokenService;
    private SecretKey jwtKey;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();

        jwtUtils = mock(JwtUtils.class);
        tenantResolver = mock(TenantResolver.class);
        mediaEntitlementService = mock(MediaEntitlementService.class);
        rotationService = mock(RefreshTokenRotationService.class);

        byte[] rawJwtBytes = new byte[48];
        java.util.Arrays.fill(rawJwtBytes, (byte) 'j');
        jwtKey = Keys.hmacShaKeyFor(rawJwtBytes);
        when(jwtUtils.key()).thenReturn(jwtKey);

        MockEnvironment prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod");
        byte[] rawHmacBytes = new byte[86];
        java.util.Arrays.fill(rawHmacBytes, (byte) 's');
        streamTokenService = new StreamTokenService(
                prodEnv,
                new String(rawHmacBytes, StandardCharsets.US_ASCII),
                "k1",
                7_200L,
                Clock.fixed(FIXED_NOW, ZoneOffset.UTC)
        );
        streamTokenService.validateConfiguration();

        mockMvc = buildMockMvc(true);

        when(tenantResolver.resolve(any())).thenReturn(TENANT_ID);
    }

    private MockMvc buildMockMvc(boolean issuanceEnabled) {
        MediaStreamTokenController controller = new MediaStreamTokenController(
                tenantResolver, mediaEntitlementService, streamTokenService, issuanceEnabled);

        RefreshCookieAuthFilter cookieFilter = new RefreshCookieAuthFilter();
        ReflectionTestUtils.setField(cookieFilter, "jwtUtils", jwtUtils);
        ReflectionTestUtils.setField(cookieFilter, "cookieName", COOKIE_NAME);
        ReflectionTestUtils.setField(cookieFilter, "rotationService", rotationService);
        when(rotationService.isEnabled()).thenReturn(true);
        when(rotationService.isUsable(any(), any(), any(), any(), any())).thenReturn(true);

        AuthTokenFilter bearerFilter = new AuthTokenFilter();
        ReflectionTestUtils.setField(bearerFilter, "jwtUtils", jwtUtils);

        return MockMvcBuilders.standaloneSetup(controller)
                .addFilters(cookieFilter, bearerFilter)
                .build();
    }

    private static RemoteCheck granted(StreamAccessBasis basis, MediaEntitlementResponse asset) {
        return new RemoteCheck(AccessDecision.ALLOWED, Optional.of(basis), Optional.of(asset));
    }

    private static RemoteCheck denied(AccessDecision decision) {
        return new RemoteCheck(decision, Optional.empty(), Optional.empty());
    }

    /** Web access stands, remote playback does not (a draft for its author, a resource, …). */
    private static RemoteCheck webOnly() {
        return new RemoteCheck(AccessDecision.ALLOWED, Optional.empty(), Optional.empty());
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private String mintBearerAccessToken(String userId) {
        String jwt = Jwts.builder()
                .subject(userId)
                .claim("name", "Buyer")
                .claim("username", "buyer")
                .claim("oauth_provider", "x")
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + 600_000L))
                .signWith(jwtKey)
                .compact();
        when(jwtUtils.validateJwtToken(jwt)).thenReturn(true);
        when(jwtUtils.isAccessTokenShaped(any())).thenReturn(true);
        return jwt;
    }

    @Test
    void freeContent_anonymousVisitor_returns200WithValidSignedToken() throws Exception {
        MediaEntitlementResponse ent = new MediaEntitlementResponse(
                true,
                "public/media/" + ENTRY_ID + "/video.mp4",
                "video/mp4",
                "inline",
                "video.mp4",
                "public/media/" + ENTRY_ID + "/hls"
        );
        when(mediaEntitlementService.checkRemotePlayback(TENANT_ID, null, ENTRY_ID))
                .thenReturn(granted(StreamAccessBasis.PUBLIC, ent));

        MvcResult mvcResult = mockMvc.perform(post("/api/media/stream-tokens/{entryId}", ENTRY_ID)
                        .with(req -> {
                            req.setServerName("750.earnlumens.org");
                            return req;
                        }))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "private, no-store"))
                .andExpect(jsonPath("$.hlsReady").value(true))
                .andExpect(jsonPath("$.contentType").value("video/mp4"))
                .andExpect(jsonPath("$.expiresAt").value(FIXED_NOW.getEpochSecond() + 7_200L))
                .andReturn();

        String body = mvcResult.getResponse().getContentAsString();
        String token = com.jayway.jsonpath.JsonPath.read(body, "$.token");
        assertTrue(token.startsWith("v2."));
        var payload = streamTokenService.verifyToken(token, ENTRY_ID, "750.earnlumens.org").orElseThrow();
        assertEquals("750", payload.tid());
        assertEquals("750.earnlumens.org", payload.h());
        assertEquals("public/media/" + ENTRY_ID + "/hls", payload.hls());
        assertEquals("pub", payload.ab());
        assertEquals("k1", payload.kid());
        assertEquals(FIXED_NOW.getEpochSecond(), payload.iat());
        assertEquals(FIXED_NOW.getEpochSecond() + 7_200L, payload.exp());
    }

    @Test
    void paidContent_anonymousVisitor_returns403DeniedLocked() throws Exception {
        when(mediaEntitlementService.checkRemotePlayback(TENANT_ID, null, ENTRY_ID))
                .thenReturn(denied(AccessDecision.DENIED_LOCKED));

        mockMvc.perform(post("/api/media/stream-tokens/{entryId}", ENTRY_ID)
                        .with(req -> {
                            req.setServerName("750.earnlumens.org");
                            return req;
                        }))
                .andExpect(status().isForbidden())
                .andExpect(header().string("Cache-Control", "private, no-store"))
                .andExpect(jsonPath("$.error").value("Forbidden"))
                .andExpect(jsonPath("$.reason").value("DENIED_LOCKED"));
    }

    @Test
    void paidContent_buyerWithBearerToken_preservesN8LitePurchasedVersion() throws Exception {
        String bearer = mintBearerAccessToken(USER_ID);
        MediaEntitlementResponse v1Pinned = new MediaEntitlementResponse(
                true,
                "private/media/" + ENTRY_ID + "/full/v1.mp4",
                "video/mp4",
                "inline",
                "v1.mp4",
                "public/media/" + ENTRY_ID + "/hls-v1"
        );
        when(mediaEntitlementService.checkRemotePlayback(TENANT_ID, USER_ID, ENTRY_ID))
                .thenReturn(granted(StreamAccessBasis.ENTITLEMENT, v1Pinned));

        MvcResult mvcResult = mockMvc.perform(post("/api/media/stream-tokens/{entryId}", ENTRY_ID)
                        .header("Authorization", "Bearer " + bearer)
                        .cookie(new Cookie(COOKIE_NAME, "cookie-ignored-when-bearer-present"))
                        .with(req -> {
                            req.setServerName("750.earnlumens.org");
                            return req;
                        }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hlsReady").value(true))
                .andReturn();

        // RefreshCookieAuthFilter must skip when Authorization: Bearer is present
        verify(rotationService, never()).isUsable(any(), any(), any(), any(), any());

        String token = com.jayway.jsonpath.JsonPath.read(mvcResult.getResponse().getContentAsString(), "$.token");
        var payload = streamTokenService.verifyToken(token, ENTRY_ID, "750.earnlumens.org").orElseThrow();
        assertEquals("private/media/" + ENTRY_ID + "/full/v1.mp4", payload.r2());
        assertEquals("public/media/" + ENTRY_ID + "/hls-v1", payload.hls());
        assertEquals("ent", payload.ab());
    }

    @Test
    void paidContent_buyerWithRefreshCookieOnly_returns200() throws Exception {
        String refreshCookieJwt = "valid.refresh.cookie";
        Claims claims = mock(Claims.class);
        when(claims.getSubject()).thenReturn(USER_ID);
        when(jwtUtils.validateJwtToken(refreshCookieJwt)).thenReturn(true);
        when(jwtUtils.getAllClaimsFromToken(refreshCookieJwt)).thenReturn(claims);

        MediaEntitlementResponse audioEnt = new MediaEntitlementResponse(
                true,
                "private/media/" + ENTRY_ID + "/track.mp3",
                "audio/mpeg",
                "inline",
                "track.mp3",
                null
        );
        when(mediaEntitlementService.checkRemotePlayback(TENANT_ID, USER_ID, ENTRY_ID))
                .thenReturn(granted(StreamAccessBasis.ARCHIVED_PURCHASE, audioEnt));

        MvcResult mvcResult = mockMvc.perform(post("/api/media/stream-tokens/{entryId}", ENTRY_ID)
                        .cookie(new Cookie(COOKIE_NAME, refreshCookieJwt))
                        .with(req -> {
                            req.setServerName("750.earnlumens.org");
                            return req;
                        }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hlsReady").value(false))
                .andExpect(jsonPath("$.contentType").value("audio/mpeg"))
                .andReturn();

        // Purchased and archived afterwards: the token says so, for the worker
        String token = com.jayway.jsonpath.JsonPath.read(mvcResult.getResponse().getContentAsString(), "$.token");
        assertEquals("arc",
                streamTokenService.verifyToken(token, ENTRY_ID, "750.earnlumens.org").orElseThrow().ab());
    }

    @Test
    void entryTheViewerMayOpenOnTheWebButNotCast_returns403RemotePlaybackUnavailable() throws Exception {
        String bearer = mintBearerAccessToken(USER_ID);
        when(mediaEntitlementService.checkRemotePlayback(TENANT_ID, USER_ID, ENTRY_ID)).thenReturn(webOnly());

        mockMvc.perform(post("/api/media/stream-tokens/{entryId}", ENTRY_ID)
                        .header("Authorization", "Bearer " + bearer)
                        .with(req -> {
                            req.setServerName("750.earnlumens.org");
                            return req;
                        }))
                .andExpect(status().isForbidden())
                .andExpect(header().string("Cache-Control", "private, no-store"))
                .andExpect(jsonPath("$.reason").value("REMOTE_PLAYBACK_UNAVAILABLE"))
                .andExpect(jsonPath("$.token").doesNotExist());
    }

    @Test
    void assetThatIsNotVideoOrAudio_isNeverSigned() throws Exception {
        for (String contentType : new String[] {"image/svg+xml", "text/html", "application/pdf", "image/png", null}) {
            MediaEntitlementResponse asset = new MediaEntitlementResponse(
                    true, "private/media/" + ENTRY_ID + "/file", contentType, "inline", "file", null);
            when(mediaEntitlementService.checkRemotePlayback(TENANT_ID, null, ENTRY_ID))
                    .thenReturn(granted(StreamAccessBasis.PUBLIC, asset));

            mockMvc.perform(post("/api/media/stream-tokens/{entryId}", ENTRY_ID)
                            .with(req -> {
                                req.setServerName("750.earnlumens.org");
                                return req;
                            }))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.reason").value("REMOTE_PLAYBACK_UNAVAILABLE"))
                    .andExpect(jsonPath("$.token").doesNotExist());
        }
    }

    @Test
    void issuanceSwitchedOff_returns503_withoutEvaluatingAnything() throws Exception {
        MockMvc switchedOff = buildMockMvc(false);

        switchedOff.perform(post("/api/media/stream-tokens/{entryId}", ENTRY_ID)
                        .with(req -> {
                            req.setServerName("750.earnlumens.org");
                            return req;
                        }))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Cache-Control", "private, no-store"))
                .andExpect(jsonPath("$.reason").value("REMOTE_PLAYBACK_DISABLED"))
                .andExpect(jsonPath("$.token").doesNotExist());

        verifyNoInteractions(mediaEntitlementService);
    }

    @Test
    void moderationBlockedEntry_returns451DeniedBlocked_evenForBuyerOrAuthor() throws Exception {
        String bearer = mintBearerAccessToken(USER_ID);
        when(mediaEntitlementService.checkRemotePlayback(TENANT_ID, USER_ID, ENTRY_ID))
                .thenReturn(denied(AccessDecision.DENIED_BLOCKED));

        mockMvc.perform(post("/api/media/stream-tokens/{entryId}", ENTRY_ID)
                        .header("Authorization", "Bearer " + bearer)
                        .with(req -> {
                            req.setServerName("750.earnlumens.org");
                            return req;
                        }))
                .andExpect(status().isUnavailableForLegalReasons())
                .andExpect(header().string("Cache-Control", "private, no-store"))
                .andExpect(jsonPath("$.error").value("Blocked"))
                .andExpect(jsonPath("$.reason").value("DENIED_BLOCKED"));
    }

    @Test
    void grantedEntryWithoutAnyMedia_returns400BadRequest() throws Exception {
        MediaEntitlementResponse noMedia = new MediaEntitlementResponse(true, null, "video/mp4", null, null, null);
        when(mediaEntitlementService.checkRemotePlayback(TENANT_ID, null, ENTRY_ID))
                .thenReturn(granted(StreamAccessBasis.PUBLIC, noMedia));

        mockMvc.perform(post("/api/media/stream-tokens/{entryId}", ENTRY_ID)
                        .with(req -> {
                            req.setServerName("750.earnlumens.org");
                            return req;
                        }))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Entry has no streamable media"));
    }

    @Test
    void invalidEntryIdFormat_returns400WithoutQueryingService() throws Exception {
        mockMvc.perform(post("/api/media/stream-tokens/{entryId}", "not-a-valid-hex-id"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Invalid entryId"));

        mockMvc.perform(post("/api/media/stream-tokens/{entryId}", "A1B2C3D4E5F60718293A4B5C"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(mediaEntitlementService);
    }

    @Test
    void multiTenantIsolation_entryOfTenantARequestedOnTenantB_returns403() throws Exception {
        String bearer = mintBearerAccessToken(USER_ID);
        when(tenantResolver.resolve(any())).thenReturn("acme");
        when(mediaEntitlementService.checkRemotePlayback("acme", USER_ID, ENTRY_ID))
                .thenReturn(denied(AccessDecision.DENIED_HIDDEN));

        mockMvc.perform(post("/api/media/stream-tokens/{entryId}", ENTRY_ID)
                        .header("Authorization", "Bearer " + bearer)
                        .with(req -> {
                            req.setServerName("acme.earnlumens.org");
                            return req;
                        }))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.reason").value("DENIED_HIDDEN"));

        verify(mediaEntitlementService).checkRemotePlayback(eq("acme"), eq(USER_ID), eq(ENTRY_ID));
        verify(mediaEntitlementService, never()).checkRemotePlayback(eq(TENANT_ID), any(), any());
    }
}
