package org.earnlumens.mediastore.web.auth;

import io.jsonwebtoken.Claims;
import jakarta.servlet.http.Cookie;
import org.earnlumens.mediastore.application.auth.AuthService;
import org.earnlumens.mediastore.application.auth.RefreshTokenRotationService;
import org.earnlumens.mediastore.application.auth.RefreshTokenRotationService.Outcome;
import org.earnlumens.mediastore.application.auth.RefreshTokenRotationService.Rotation;
import org.earnlumens.mediastore.application.user.UserService;
import org.earnlumens.mediastore.domain.user.model.User;
import org.earnlumens.mediastore.infrastructure.security.jwt.JwtUtils;
import org.earnlumens.mediastore.infrastructure.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AuthControllerTest {

    private MockMvc mockMvc;
    private JwtUtils jwtUtils;
    private AuthService authService;
    private UserService userService;
    private RefreshTokenRotationService rotationService;

    @BeforeEach
    void setUp() {
        jwtUtils = mock(JwtUtils.class);
        authService = mock(AuthService.class);
        userService = mock(UserService.class);
        rotationService = mock(RefreshTokenRotationService.class);
        // Pre-existing tests cover the stateless path (= rollback flag off).
        when(rotationService.isEnabled()).thenReturn(false);

        AuthController controller = new AuthController(jwtUtils, authService, userService, rotationService);

        // Simular @Value para tests standalone.
        // cookieDomain is intentionally blank to mirror production: the
        // refresh cookie must be host-only so it stays per-tenant.
        ReflectionTestUtils.setField(controller, "cookieDomain", "");
        ReflectionTestUtils.setField(controller, "cookieSecure", false);
        ReflectionTestUtils.setField(controller, "cookieName", "_rFTo");
        ReflectionTestUtils.setField(controller, "cookieExpirationMs", 1814400000); // 21d

        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

        // Real requests reach the controller AFTER TenantFilter has populated
        // TenantContext from the request host. Standalone MockMvc skips the
        // filter chain, so set the context manually for the default tenant.
        TenantContext.set("earnlumens");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void createSession_whenUuidMissing_returns400() throws Exception {
        mockMvc.perform(post("/api/auth/session"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("UUID inválido"));

        verifyNoInteractions(authService);
        verifyNoInteractions(jwtUtils);
    }

    @Test
    void createSession_whenUuidBlank_returns400() throws Exception {
        mockMvc.perform(post("/api/auth/session").header("UUID", "   "))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("UUID inválido"));

        verifyNoInteractions(authService);
        verifyNoInteractions(jwtUtils);
    }

    @Test
    void createSession_whenUuidInvalidFormat_returns400() throws Exception {
        mockMvc.perform(post("/api/auth/session").header("UUID", "not-a-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Formato de UUID inválido"));

        verifyNoInteractions(authService);
        verifyNoInteractions(jwtUtils);
    }

    @Test
    void createSession_whenUuidNotFound_returns401() throws Exception {
        String uuid = "123e4567-e89b-12d3-a456-426614174000";
        when(authService.findUserByTempUUID(uuid)).thenReturn(Optional.empty());

        mockMvc.perform(post("/api/auth/session").header("UUID", uuid))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("UUID no válido o ya utilizado"));

        verify(authService).findUserByTempUUID(uuid);
        verifyNoInteractions(jwtUtils);
    }

    @Test
    void createSession_whenUuidValid_setsCookieAndReturnsAccessToken() throws Exception {
        String uuid = "123e4567-e89b-12d3-a456-426614174000";

        User user = new User();
        user.setOauthUserId("oauth-id");
        user.setUsername("user123");
        user.setDisplayName("Display");
        user.setOauthProvider("x");

        when(authService.findUserByTempUUID(uuid)).thenReturn(Optional.of(user));
        when(jwtUtils.generateJwtToken(user)).thenReturn("access.jwt");
        when(jwtUtils.generateRefreshToken(user, "earnlumens")).thenReturn("refresh.jwt");

        mockMvc.perform(post("/api/auth/session").header("UUID", uuid))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").value("access.jwt"))
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.containsString("_rFTo=refresh.jwt")))
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.containsString("HttpOnly")))
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.containsString("SameSite=Strict")))
                // Domain attribute must be absent so the cookie stays host-only.
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("Domain="))));

        verify(authService).findUserByTempUUID(uuid);
        verify(jwtUtils).generateJwtToken(user);
        verify(jwtUtils).generateRefreshToken(user, "earnlumens");
    }

    @Test
    void createSession_passesCurrentTenantToRefreshTokenGeneration() throws Exception {
        // Defence in depth: every refresh token must be bound to the tenant
        // that emitted the session. This test asserts the wiring.
        TenantContext.set("acme");

        String uuid = "123e4567-e89b-12d3-a456-426614174000";

        User user = new User();
        user.setOauthUserId("oauth-id");
        user.setUsername("user123");
        user.setOauthProvider("x");

        when(authService.findUserByTempUUID(uuid)).thenReturn(Optional.of(user));
        when(jwtUtils.generateJwtToken(user)).thenReturn("access.jwt");
        when(jwtUtils.generateRefreshToken(user, "acme")).thenReturn("refresh.jwt");

        mockMvc.perform(post("/api/auth/session").header("UUID", uuid))
                .andExpect(status().isOk());

        verify(jwtUtils).generateRefreshToken(user, "acme");
    }

    @Test
    void refreshAccessToken_whenNoCookies_returns401() throws Exception {
        mockMvc.perform(post("/api/auth/refresh"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("Unauthorized"));

        verifyNoInteractions(jwtUtils);
    }

    @Test
    void refreshAccessToken_whenMissingRefreshCookie_returns401() throws Exception {
        mockMvc.perform(post("/api/auth/refresh").cookie(new Cookie("other", "x")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("Unauthorized"));

        verifyNoInteractions(jwtUtils);
    }

    @Test
    void refreshAccessToken_whenRefreshInvalid_returns401() throws Exception {
        when(jwtUtils.validateJwtToken("refresh.jwt")).thenReturn(false);

        mockMvc.perform(post("/api/auth/refresh").cookie(new Cookie("_rFTo", "refresh.jwt")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("Unauthorized"));

        verify(jwtUtils).validateJwtToken("refresh.jwt");
        verify(jwtUtils, never()).getAllClaimsFromToken(any());
        verify(jwtUtils, never()).generateAccessTokenFromClaims(any(), any());
    }

    @Test
    void refreshAccessToken_whenRefreshValid_returnsNewAccessToken() throws Exception {
        Claims claims = mock(Claims.class);

        when(jwtUtils.validateJwtToken("refresh.jwt")).thenReturn(true);
        when(jwtUtils.getAllClaimsFromToken("refresh.jwt")).thenReturn(claims);
        when(jwtUtils.getTenantIdFromClaims(claims)).thenReturn("earnlumens");
        when(jwtUtils.generateAccessTokenFromClaims(eq(claims), any())).thenReturn("new.access.jwt");

        mockMvc.perform(post("/api/auth/refresh").cookie(new Cookie("_rFTo", "refresh.jwt")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").value("new.access.jwt"));

        verify(jwtUtils).validateJwtToken("refresh.jwt");
        verify(jwtUtils).getAllClaimsFromToken("refresh.jwt");
        verify(jwtUtils).getTenantIdFromClaims(claims);
        verify(jwtUtils).generateAccessTokenFromClaims(eq(claims), any());
    }

    @Test
    void refreshAccessToken_whenRefreshTenantDiffersFromRequestTenant_returns401() throws Exception {
        // Refresh cookie belongs to "acme" but the request is hitting the
        // "earnlumens" tenant. Even though the JWT signature is valid, this
        // must be refused — otherwise a leaked cookie would mint access
        // tokens in a tenant the original session never belonged to.
        Claims claims = mock(Claims.class);

        when(jwtUtils.validateJwtToken("refresh.jwt")).thenReturn(true);
        when(jwtUtils.getAllClaimsFromToken("refresh.jwt")).thenReturn(claims);
        when(jwtUtils.getTenantIdFromClaims(claims)).thenReturn("acme");

        mockMvc.perform(post("/api/auth/refresh").cookie(new Cookie("_rFTo", "refresh.jwt")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("Unauthorized"));

        verify(jwtUtils).getTenantIdFromClaims(claims);
        verify(jwtUtils, never()).generateAccessTokenFromClaims(any(), any());
    }

    @Test
    void refreshAccessToken_whenRefreshHasNoTenantClaim_returns401() throws Exception {
        // Legacy refresh tokens minted before the migration carry no
        // tenant_id claim. They must be rejected so users are forced to
        // re-authenticate against their tenant.
        Claims claims = mock(Claims.class);

        when(jwtUtils.validateJwtToken("refresh.jwt")).thenReturn(true);
        when(jwtUtils.getAllClaimsFromToken("refresh.jwt")).thenReturn(claims);
        when(jwtUtils.getTenantIdFromClaims(claims)).thenReturn(null);

        mockMvc.perform(post("/api/auth/refresh").cookie(new Cookie("_rFTo", "refresh.jwt")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("Unauthorized"));

        verify(jwtUtils, never()).generateAccessTokenFromClaims(any(), any());
    }

    @Test
    void refreshAccessToken_onCustomDomainOfSameTenant_succeeds() throws Exception {
        // Custom-domain-upgrade 3.4: a request arriving via a custom domain
        // resolves (through TenantResolver/TenantFilter) to the SAME canonical
        // tenantId as the subdomain. A cookie minted on the subdomain and
        // replayed on the tenant's own domain therefore refreshes fine — the
        // tenant_id claim does not change. Browsers never send it cross-host
        // anyway (host-only + SameSite=Strict); this asserts the server-side
        // invariant.
        TenantContext.set("acme"); // as resolved from acme's ACTIVE custom domain
        Claims claims = mock(Claims.class);

        when(jwtUtils.validateJwtToken("refresh.jwt")).thenReturn(true);
        when(jwtUtils.getAllClaimsFromToken("refresh.jwt")).thenReturn(claims);
        when(jwtUtils.getTenantIdFromClaims(claims)).thenReturn("acme");
        when(jwtUtils.generateAccessTokenFromClaims(eq(claims), any())).thenReturn("new.access.jwt");

        mockMvc.perform(post("/api/auth/refresh").cookie(new Cookie("_rFTo", "refresh.jwt")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").value("new.access.jwt"));
    }

    @Test
    void refreshAccessToken_onCustomDomainOfOtherTenant_returns401() throws Exception {
        // Custom-domain-upgrade 3.4: a cookie replayed against a custom domain
        // that resolves to a DIFFERENT tenant must be refused (same tenant_id
        // pinning that already protects subdomains).
        TenantContext.set("bob"); // as resolved from bob's ACTIVE custom domain
        Claims claims = mock(Claims.class);

        when(jwtUtils.validateJwtToken("refresh.jwt")).thenReturn(true);
        when(jwtUtils.getAllClaimsFromToken("refresh.jwt")).thenReturn(claims);
        when(jwtUtils.getTenantIdFromClaims(claims)).thenReturn("acme");

        mockMvc.perform(post("/api/auth/refresh").cookie(new Cookie("_rFTo", "refresh.jwt")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("Unauthorized"));

        verify(jwtUtils, never()).generateAccessTokenFromClaims(any(), any());
    }

    @Test
    void logout_clearsCookieAndReturnsSuccess() throws Exception {
        mockMvc.perform(post("/api/auth/logout"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Logged out successfully"))
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.containsString("_rFTo=")))
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.containsString("Max-Age=0")))
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.containsString("HttpOnly")))
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.containsString("SameSite=Strict")))
                // Domain attribute must be absent so the clear-cookie matches the live cookie's host scope.
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("Domain="))));

        verifyNoInteractions(jwtUtils);
        verifyNoInteractions(authService);
    }

    // ─── rotation (mediastore.auth.refreshRotation=true) ──────────────────

    private Claims rotatingClaims(String tenant, String familyId, String jti) {
        Claims claims = mock(Claims.class);
        when(claims.getSubject()).thenReturn("oauth-id");
        when(claims.getId()).thenReturn(jti);
        when(claims.getExpiration()).thenReturn(Date.from(Instant.now().plus(10, ChronoUnit.DAYS)));
        when(jwtUtils.validateJwtToken("refresh.jwt")).thenReturn(true);
        when(jwtUtils.getAllClaimsFromToken("refresh.jwt")).thenReturn(claims);
        when(jwtUtils.getTenantIdFromClaims(claims)).thenReturn(tenant);
        when(jwtUtils.getFamilyIdFromClaims(claims)).thenReturn(familyId);
        when(jwtUtils.generateAccessTokenFromClaims(eq(claims), any())).thenReturn("new.access.jwt");
        when(rotationService.isEnabled()).thenReturn(true);
        return claims;
    }

    @Test
    void createSession_withRotation_startsFamilyAndEmbedsIds() throws Exception {
        when(rotationService.isEnabled()).thenReturn(true);
        String uuid = "123e4567-e89b-12d3-a456-426614174000";
        User user = new User();
        user.setOauthUserId("oauth-id");
        Date exp = new Date(System.currentTimeMillis() + 1_000_000);

        when(authService.findUserByTempUUID(uuid)).thenReturn(Optional.of(user));
        when(jwtUtils.generateJwtToken(user)).thenReturn("access.jwt");
        when(jwtUtils.newRefreshExpiration()).thenReturn(exp);
        when(rotationService.startFamily("earnlumens", "oauth-id", exp.toInstant()))
                .thenReturn(new RefreshTokenRotationService.FamilyIds("fam-1", "jti-1"));
        when(jwtUtils.generateRefreshToken(user, "earnlumens", "fam-1", "jti-1", exp)).thenReturn("refresh.jwt");

        mockMvc.perform(post("/api/auth/session").header("UUID", uuid))
                .andExpect(status().isOk())
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.containsString("_rFTo=refresh.jwt")))
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("Domain="))));

        verify(jwtUtils, never()).generateRefreshToken(user, "earnlumens");
    }

    @Test
    void refresh_withRotation_rotated_setsNewHostOnlyCookie() throws Exception {
        Claims claims = rotatingClaims("earnlumens", "fam-1", "jti-1");
        when(rotationService.rotate(eq("earnlumens"), eq("oauth-id"), eq("fam-1"), eq("jti-1"), eq("refresh.jwt"), any()))
                .thenReturn(new Rotation(Outcome.ROTATED, "fam-1", "jti-2"));
        when(jwtUtils.generateRotatedRefreshToken(claims, "fam-1", "jti-2")).thenReturn("rotated.jwt");

        mockMvc.perform(post("/api/auth/refresh").cookie(new Cookie("_rFTo", "refresh.jwt")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").value("new.access.jwt"))
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.containsString("_rFTo=rotated.jwt")))
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.containsString("HttpOnly")))
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.containsString("SameSite=Strict")))
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("Max-Age=0"))))
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("Domain="))));
    }

    @Test
    void refresh_withRotation_grace_returnsAccessTokenWithoutCookie() throws Exception {
        rotatingClaims("earnlumens", "fam-1", "jti-1");
        when(rotationService.rotate(any(), any(), any(), any(), any(), any()))
                .thenReturn(new Rotation(Outcome.GRACE, "fam-1", "jti-2"));

        mockMvc.perform(post("/api/auth/refresh").cookie(new Cookie("_rFTo", "refresh.jwt")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").value("new.access.jwt"))
                .andExpect(header().doesNotExist("Set-Cookie"));

        verify(jwtUtils, never()).generateRotatedRefreshToken(any(), any(), any());
    }

    @Test
    void refresh_withRotation_reuse_returns401AndClearsCookie() throws Exception {
        rotatingClaims("earnlumens", "fam-1", "jti-old");
        when(rotationService.rotate(any(), any(), any(), any(), any(), any()))
                .thenReturn(new Rotation(Outcome.REUSE_DETECTED, null, null));

        mockMvc.perform(post("/api/auth/refresh").cookie(new Cookie("_rFTo", "refresh.jwt")))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.containsString("Max-Age=0")));

        verify(jwtUtils, never()).generateAccessTokenFromClaims(any(), any());
    }

    @Test
    void refresh_withRotation_tenantMismatch_neverTouchesFamilyState() throws Exception {
        rotatingClaims("acme", "fam-1", "jti-1");

        mockMvc.perform(post("/api/auth/refresh").cookie(new Cookie("_rFTo", "refresh.jwt")))
                .andExpect(status().isUnauthorized());

        verify(rotationService, never()).rotate(any(), any(), any(), any(), any(), any());
    }

    @Test
    void refresh_withRotationDisabled_neverRotates() throws Exception {
        Claims claims = mock(Claims.class);
        when(jwtUtils.validateJwtToken("refresh.jwt")).thenReturn(true);
        when(jwtUtils.getAllClaimsFromToken("refresh.jwt")).thenReturn(claims);
        when(jwtUtils.getTenantIdFromClaims(claims)).thenReturn("earnlumens");
        when(jwtUtils.generateAccessTokenFromClaims(eq(claims), any())).thenReturn("new.access.jwt");

        mockMvc.perform(post("/api/auth/refresh").cookie(new Cookie("_rFTo", "refresh.jwt")))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Set-Cookie"));

        verify(rotationService, never()).rotate(any(), any(), any(), any(), any(), any());
    }

    @Test
    void logout_withRotation_revokesFamilyAndClearsCookie() throws Exception {
        Claims claims = rotatingClaims("earnlumens", "fam-1", "jti-1");

        mockMvc.perform(post("/api/auth/logout").cookie(new Cookie("_rFTo", "refresh.jwt")))
                .andExpect(status().isOk())
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.containsString("Max-Age=0")));

        verify(rotationService).revoke("earnlumens", "oauth-id", "fam-1", "refresh.jwt",
                claims.getExpiration().toInstant());
    }

    @Test
    void logout_withRotation_otherTenantsCookie_doesNotRevoke() throws Exception {
        rotatingClaims("acme", "fam-1", "jti-1");

        mockMvc.perform(post("/api/auth/logout").cookie(new Cookie("_rFTo", "refresh.jwt")))
                .andExpect(status().isOk())
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.containsString("Max-Age=0")));

        verify(rotationService, never()).revoke(any(), any(), any(), any(), any());
    }

    @Test
    void logout_withRotation_revocationFailure_stillClearsCookie() throws Exception {
        rotatingClaims("earnlumens", "fam-1", "jti-1");
        doThrow(new IllegalStateException("db down")).when(rotationService).revoke(any(), any(), any(), any(), any());

        mockMvc.perform(post("/api/auth/logout").cookie(new Cookie("_rFTo", "refresh.jwt")))
                .andExpect(status().isOk())
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.containsString("Max-Age=0")));
    }
}
