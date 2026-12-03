package org.earnlumens.mediastore.web.auth;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.earnlumens.mediastore.application.auth.AuthService;
import org.earnlumens.mediastore.application.auth.RefreshTokenRotationService;
import org.earnlumens.mediastore.application.user.UserService;
import org.earnlumens.mediastore.domain.user.model.User;
import org.earnlumens.mediastore.infrastructure.security.jwt.JwtUtils;
import org.earnlumens.mediastore.infrastructure.tenant.TenantContext;
import io.jsonwebtoken.Claims;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Date;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    private final JwtUtils jwtUtils;
    private final AuthService authService;
    private final UserService userService;
    private final RefreshTokenRotationService rotationService;

    /**
     * Cookie {@code Domain} attribute. Defaults to empty in the base
     * configuration so the refresh cookie is host-only by default — i.e.
     * scoped exactly to the host that emitted it (e.g. {@code acme.earnlumens.org}),
     * never sent to sibling tenants. This is the primary mechanism that keeps
     * sessions isolated per tenant. Override per environment ONLY if you
     * understand the cross-tenant implications.
     */
    @Value("${mediastore.sec.cookieDomain:}")
    private String cookieDomain;

    @Value("${mediastore.sec.cookieSecure:true}")
    private boolean cookieSecure;

    @Value("${mediastore.sec.cookieName}")
    private String cookieName;

    @Value("${mediastore.app.jwtRefreshExpirationMs}")
    private int cookieExpirationMs;

    public AuthController(JwtUtils jwtUtils, AuthService authService, UserService userService,
                          RefreshTokenRotationService rotationService) {
        this.jwtUtils = jwtUtils;
        this.authService = authService;
        this.userService = userService;
        this.rotationService = rotationService;
    }

    @PostMapping("/session")
    public ResponseEntity<?> createSession(
            @RequestHeader(value = "UUID", required = false) String tempUUID,
            HttpServletResponse response
    ) {
        if (tempUUID == null || tempUUID.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "UUID inválido"));
        }

        try {
            UUID.fromString(tempUUID);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "Formato de UUID inválido"));
        }

        Optional<User> optionalUser = authService.findUserByTempUUID(tempUUID);
        if (optionalUser.isEmpty()) {
            return ResponseEntity.status(401).body(Map.of("error", "UUID no válido o ya utilizado"));
        }

        User user = optionalUser.get();

        // Account-ban gate. The {@code blocked} flag on the User document is the
        // canonical "this account is barred" signal across the platform; without
        // this check a moderator-issued ban would have no actual effect and the
        // user could simply re-exchange their tempUUID for a fresh JWT.
        // Temporary bans whose {@code banExpiresAt} lies in the past are auto-
        // lifted here so a 7-day strike does not require manual cleanup.
        if (user.isBlocked()) {
            if (user.getBanExpiresAt() != null
                    && user.getBanExpiresAt().isBefore(java.time.LocalDateTime.now())) {
                authService.lazyUnblockExpired(user);
            } else {
                return ResponseEntity.status(403).body(buildBanResponse(user));
            }
        }

        // Pin the refresh token to the tenant the session is being opened in.
        // TenantFilter has already populated TenantContext from the request
        // host. The refresh endpoint will reject any later /refresh attempt
        // whose request tenant does not match this claim.
        String tenantId = TenantContext.require();

        String accessToken = jwtUtils.generateJwtToken(user);
        String refreshToken;
        if (rotationService.isEnabled()) {
            Date expiration = jwtUtils.newRefreshExpiration();
            RefreshTokenRotationService.FamilyIds ids =
                    rotationService.startFamily(tenantId, user.getOauthUserId(), expiration.toInstant());
            refreshToken = jwtUtils.generateRefreshToken(user, tenantId, ids.familyId(), ids.jti(), expiration);
        } else {
            refreshToken = jwtUtils.generateRefreshToken(user, tenantId);
        }

        response.addHeader("Set-Cookie", buildSessionCookie(refreshToken, Duration.ofMillis(cookieExpirationMs)).toString());
        return ResponseEntity.ok(Map.of("accessToken", accessToken));
    }

    @PostMapping("/refresh")
    public ResponseEntity<?> refreshAccessToken(HttpServletRequest request, HttpServletResponse response) {
        try {
            String refreshToken = readRefreshCookie(request);
            if (refreshToken == null || !jwtUtils.validateJwtToken(refreshToken)) {
                return unauthorizedResponse();
            }

            var claims = jwtUtils.getAllClaimsFromToken(refreshToken);

            // Defence in depth: even if the refresh cookie somehow reached a
            // different tenant origin (browser bug, manual cookie copy, future
            // Domain attribute regression), refuse to mint an access token
            // outside the tenant the original session was opened in.
            String tokenTenant = jwtUtils.getTenantIdFromClaims(claims);
            String requestTenant = TenantContext.require();
            if (tokenTenant == null || !tokenTenant.equals(requestTenant)) {
                return unauthorizedResponse();
            }

            // Account-ban gate on refresh. Even with a syntactically valid
            // refresh cookie, a banned account must not be able to mint new
            // access tokens. The DB hit per refresh is acceptable because
            // refresh is a low-frequency operation (once per access-token
            // lifetime, default 15-30 min).
            String oauthUserId = claims.getSubject();
            User refreshUser = null;
            if (oauthUserId != null) {
                Optional<User> userOpt = userService.findByOauthUserId(oauthUserId);
                if (userOpt.isPresent()) {
                    User user = userOpt.get();
                    if (user.isBlocked()) {
                        if (user.getBanExpiresAt() != null
                                && user.getBanExpiresAt().isBefore(java.time.LocalDateTime.now())) {
                            authService.lazyUnblockExpired(user);
                        } else {
                            return ResponseEntity.status(403).body(buildBanResponse(user));
                        }
                    }
                    refreshUser = user;
                }
            }

            if (rotationService.isEnabled()) {
                if (oauthUserId == null) {
                    return unauthorizedResponse();
                }
                RefreshTokenRotationService.Rotation rotation = rotationService.rotate(
                        tokenTenant, oauthUserId, jwtUtils.getFamilyIdFromClaims(claims), claims.getId(),
                        refreshToken, claims.getExpiration().toInstant());
                switch (rotation.outcome()) {
                    case ROTATED -> {
                        String rotated = jwtUtils.generateRotatedRefreshToken(claims, rotation.familyId(), rotation.jti());
                        Duration remaining = Duration.between(Instant.now(), claims.getExpiration().toInstant());
                        response.addHeader("Set-Cookie", buildSessionCookie(rotated, remaining).toString());
                    }
                    // Another tab rotated a moment ago; its response carries the new cookie.
                    case GRACE -> { }
                    default -> {
                        response.addHeader("Set-Cookie", buildLogoutCookie().toString());
                        return unauthorizedResponse();
                    }
                }
            }

            // Mint with the user's CURRENT language preferences as claims
            // (P1-1) — the user doc was just loaded for the ban gate, so this
            // costs nothing extra. When the doc is missing, the token simply
            // carries no language claims and feeds fall back to a DB lookup.
            String newAccessToken = jwtUtils.generateAccessTokenFromClaims(claims, refreshUser);
            return ResponseEntity.ok(Map.of("accessToken", newAccessToken));
        } catch (Exception e) {
            return unauthorizedResponse();
        }
    }

    @PostMapping("/logout")
    public ResponseEntity<?> logout(HttpServletRequest request, HttpServletResponse response) {
        if (rotationService.isEnabled()) {
            revokeFamilyOf(readRefreshCookie(request));
        }
        // Emit a cookie with the same name + Domain attributes as the live
        // session cookie but Max-Age=0, so the browser drops it immediately.
        response.addHeader("Set-Cookie", buildLogoutCookie().toString());
        return ResponseEntity.ok(Map.of("message", "Logged out successfully"));
    }

    /** Best effort: logout must clear the cookie even if revocation fails. */
    private void revokeFamilyOf(String refreshToken) {
        if (refreshToken == null) {
            return;
        }
        try {
            if (!jwtUtils.validateJwtToken(refreshToken)) {
                return;
            }
            Claims claims = jwtUtils.getAllClaimsFromToken(refreshToken);
            String tokenTenant = jwtUtils.getTenantIdFromClaims(claims);
            if (tokenTenant == null || !tokenTenant.equals(TenantContext.require()) || claims.getSubject() == null) {
                return;
            }
            rotationService.revoke(tokenTenant, claims.getSubject(), jwtUtils.getFamilyIdFromClaims(claims),
                    refreshToken, claims.getExpiration().toInstant());
        } catch (Exception e) {
            log.warn("[Auth] Could not revoke refresh-token family on logout: {}", e.getClass().getSimpleName());
        }
    }

    private String readRefreshCookie(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        return Arrays.stream(cookies)
                .filter(c -> cookieName.equals(c.getName()))
                .map(Cookie::getValue)
                .findFirst()
                .orElse(null);
    }

    /**
     * Builds the live refresh-token cookie. The {@code Domain} attribute is
     * intentionally omitted when {@link #cookieDomain} is blank, which makes
     * the cookie host-only and per-tenant. Setting a {@code Domain} attribute
     * here would re-introduce cross-tenant cookie leakage.
     */
    private ResponseCookie buildSessionCookie(String refreshToken, Duration maxAge) {
        ResponseCookie.ResponseCookieBuilder builder = ResponseCookie.from(cookieName, refreshToken)
                .httpOnly(true)
                .secure(cookieSecure)
                .path("/")
                .maxAge(maxAge.isNegative() ? Duration.ZERO : maxAge)
                .sameSite("Strict");
        if (cookieDomain != null && !cookieDomain.isBlank()) {
            builder.domain(cookieDomain);
        }
        return builder.build();
    }

    private ResponseCookie buildLogoutCookie() {
        ResponseCookie.ResponseCookieBuilder builder = ResponseCookie.from(cookieName, "")
                .httpOnly(true)
                .secure(cookieSecure)
                .path("/")
                .maxAge(0)
                .sameSite("Strict");
        if (cookieDomain != null && !cookieDomain.isBlank()) {
            builder.domain(cookieDomain);
        }
        return builder.build();
    }

    private ResponseEntity<?> unauthorizedResponse() {
        return ResponseEntity.status(401).body(Map.of("error", "Unauthorized"));
    }

    /**
     * Structured payload for the 403 returned to a banned account at login.
     * The frontend uses {@code error == "ACCOUNT_BANNED"} to render a dedicated
     * status screen instead of the generic auth-error toast. Fields are kept
     * minimal on purpose — we do not leak the moderator identity.
     */
    private Map<String, Object> buildBanResponse(User user) {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("error", "ACCOUNT_BANNED");
        body.put("banType", user.getBanType() != null ? user.getBanType() : "PERMA_BAN");
        if (user.getBanReason() != null) body.put("reason", user.getBanReason());
        if (user.getBanExpiresAt() != null) body.put("expiresAt", user.getBanExpiresAt().toString());
        if (user.getBlockedAt() != null) body.put("issuedAt", user.getBlockedAt().toString());
        return body;
    }
}
