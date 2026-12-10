package org.earnlumens.mediastore.infrastructure.security.jwt;

import io.jsonwebtoken.Claims;
import org.earnlumens.mediastore.domain.user.model.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Date;

import static org.junit.jupiter.api.Assertions.*;

class JwtUtilsTest {

    private JwtUtils jwtUtils;

    @BeforeEach
    void setUp() {
        jwtUtils = new JwtUtils();
        // 32+ bytes (HS256 requirement in JwtUtils.key())
        ReflectionTestUtils.setField(jwtUtils, "jwtSecret", "0123456789abcdef0123456789abcdef");
        // Defaults for tests; individual tests may override.
        // Lifetimes are tens of seconds on purpose: a JWT stores exp in whole seconds, so a
        // token issued late in a second with a 1 s lifetime can already be expired when the
        // next line parses it. No test here waits for a token to expire.
        ReflectionTestUtils.setField(jwtUtils, "jwtExpirationMs", 60_000);
        ReflectionTestUtils.setField(jwtUtils, "jwtRefreshExpirationMs", 120_000);
    }

    @Test
    void key_whenSecretTooShort_throws() {
        ReflectionTestUtils.setField(jwtUtils, "jwtSecret", "short-secret");
        assertThrows(IllegalArgumentException.class, () -> jwtUtils.key());
    }

    @Test
    void generateJwtToken_setsSubjectAndClaimsAndExpirationApprox() {
        User user = new User();
        user.setOauthUserId("oauth-id");
        user.setDisplayName("Display");
        user.setUsername("user123");
        user.setProfileImageUrl("https://example.com/a.png");
        user.setOauthProvider("x");
        user.setFollowersCount(42);

        String token = jwtUtils.generateJwtToken(user);
        assertNotNull(token);

        Claims claims = jwtUtils.getAllClaimsFromToken(token);

        assertEquals("oauth-id", claims.getSubject());
        assertEquals("Display", claims.get("name"));
        assertEquals("user123", claims.get("username"));
        assertEquals("https://example.com/a.png", claims.get("profile_image_url"));
        assertEquals("x", claims.get("oauth_provider"));
        assertEquals(42, ((Number) claims.get("followers_count")).intValue());

        Date iat = claims.getIssuedAt();
        Date exp = claims.getExpiration();
        assertNotNull(iat);
        assertNotNull(exp);

        long deltaMs = exp.getTime() - iat.getTime();
        // Allow jitter due to system clock granularity and execution time
        assertTrue(deltaMs >= 59_900 && deltaMs <= 61_500, "expiration delta out of expected range: " + deltaMs);
    }

    @Test
    void generateRefreshToken_usesRefreshExpirationApprox() {
        ReflectionTestUtils.setField(jwtUtils, "jwtRefreshExpirationMs", 5_000);

        User user = new User();
        user.setOauthUserId("oauth-id");
        user.setDisplayName("Display");
        user.setUsername("user123");
        user.setProfileImageUrl("https://example.com/a.png");
        user.setOauthProvider("x");
        user.setFollowersCount(42);

        String token = jwtUtils.generateRefreshToken(user, "acme");
        Claims claims = jwtUtils.getAllClaimsFromToken(token);

        long deltaMs = claims.getExpiration().getTime() - claims.getIssuedAt().getTime();
        assertTrue(deltaMs >= 4_500 && deltaMs <= 7_000, "refresh expiration delta out of expected range: " + deltaMs);
    }

    @Test
    void generateRefreshToken_embedsTenantIdClaim() {
        User user = new User();
        user.setOauthUserId("oauth-id");
        user.setUsername("user123");
        user.setOauthProvider("x");

        String token = jwtUtils.generateRefreshToken(user, "acme");
        Claims claims = jwtUtils.getAllClaimsFromToken(token);

        assertEquals("acme", jwtUtils.getTenantIdFromClaims(claims));
    }

    @Test
    void generateRefreshToken_whenTenantNullOrBlank_throws() {
        User user = new User();
        user.setOauthUserId("oauth-id");
        user.setUsername("user123");
        user.setOauthProvider("x");

        assertThrows(IllegalArgumentException.class, () -> jwtUtils.generateRefreshToken(user, null));
        assertThrows(IllegalArgumentException.class, () -> jwtUtils.generateRefreshToken(user, ""));
        assertThrows(IllegalArgumentException.class, () -> jwtUtils.generateRefreshToken(user, "   "));
    }

    @Test
    void getTenantIdFromClaims_whenClaimMissing_returnsNull() {
        // Use a generous expiration so the access token is still valid by the
        // time we parse its claims back; the default 1s in setUp() can race.
        ReflectionTestUtils.setField(jwtUtils, "jwtExpirationMs", 60_000);

        User user = new User();
        user.setOauthUserId("oauth-id");
        user.setUsername("user123");
        user.setOauthProvider("x");

        // Access tokens deliberately do NOT carry the tenant claim.
        String access = jwtUtils.generateJwtToken(user);
        Claims claims = jwtUtils.getAllClaimsFromToken(access);

        assertNull(jwtUtils.getTenantIdFromClaims(claims));
    }

    @Test
    void generateJwtToken_embedsLanguagePreferenceClaims() {
        ReflectionTestUtils.setField(jwtUtils, "jwtExpirationMs", 60_000);

        User user = new User();
        user.setOauthUserId("oauth-id");
        user.setUsername("user123");
        user.setOauthProvider("x");
        user.setContentLanguages(java.util.List.of("es", "en"));
        user.setIncludeMulti(false);
        user.setShowAllLanguages(true);

        Claims claims = jwtUtils.getAllClaimsFromToken(jwtUtils.generateJwtToken(user));

        assertEquals(java.util.List.of("es", "en"), claims.get("content_languages"));
        assertEquals(Boolean.FALSE, claims.get("include_multi"));
        assertEquals(Boolean.TRUE, claims.get("show_all_languages"));
    }

    @Test
    void generateJwtToken_languageClaimsDefaultsWhenUnset() {
        ReflectionTestUtils.setField(jwtUtils, "jwtExpirationMs", 60_000);

        User user = new User();
        user.setOauthUserId("oauth-id");
        user.setUsername("user123");
        user.setOauthProvider("x");

        Claims claims = jwtUtils.getAllClaimsFromToken(jwtUtils.generateJwtToken(user));

        assertEquals(java.util.List.of(), claims.get("content_languages"));
        assertEquals(Boolean.TRUE, claims.get("include_multi"));
        assertEquals(Boolean.FALSE, claims.get("show_all_languages"));
    }

    @Test
    void generateAccessTokenFromClaims_withUser_mintsFreshLanguageClaims() {
        ReflectionTestUtils.setField(jwtUtils, "jwtExpirationMs", 60_000);

        User user = new User();
        user.setOauthUserId("oauth-id");
        user.setUsername("user123");
        user.setOauthProvider("x");

        String refresh = jwtUtils.generateRefreshToken(user, "earnlumens");
        Claims refreshClaims = jwtUtils.getAllClaimsFromToken(refresh);

        // Preferences changed AFTER the refresh token was minted — the new
        // access token must carry the CURRENT values, not stale ones.
        user.setContentLanguages(java.util.List.of("fr"));
        user.setIncludeMulti(false);

        Claims accessClaims = jwtUtils.getAllClaimsFromToken(
                jwtUtils.generateAccessTokenFromClaims(refreshClaims, user));

        assertEquals(java.util.List.of("fr"), accessClaims.get("content_languages"));
        assertEquals(Boolean.FALSE, accessClaims.get("include_multi"));
    }

    @Test
    void generateAccessTokenFromClaims_withoutUser_omitsLanguageClaims() {
        ReflectionTestUtils.setField(jwtUtils, "jwtExpirationMs", 60_000);

        User user = new User();
        user.setOauthUserId("oauth-id");
        user.setUsername("user123");
        user.setOauthProvider("x");

        String refresh = jwtUtils.generateRefreshToken(user, "earnlumens");
        Claims refreshClaims = jwtUtils.getAllClaimsFromToken(refresh);

        Claims accessClaims = jwtUtils.getAllClaimsFromToken(
                jwtUtils.generateAccessTokenFromClaims(refreshClaims, null));

        // Legacy fallback: consumers detect the missing claim and use the DB.
        assertNull(accessClaims.get("content_languages"));
    }

    @Test
    void validateJwtToken_whenTampered_returnsFalse() {
        User user = new User();
        user.setOauthUserId("oauth-id");
        user.setDisplayName("Display");
        user.setUsername("user123");
        user.setProfileImageUrl("https://example.com/a.png");
        user.setOauthProvider("x");
        user.setFollowersCount(42);

        String token = jwtUtils.generateJwtToken(user);
        assertTrue(jwtUtils.validateJwtToken(token));

        String[] parts = token.split("\\.");
        assertEquals(3, parts.length);

        String signature = parts[2];
        int indexToFlip = signature.length() / 2;
        char original = signature.charAt(indexToFlip);
        char replacement = (original == 'a') ? 'b' : 'a';

        String tamperedSignature = signature.substring(0, indexToFlip) + replacement + signature.substring(indexToFlip + 1);
        String tampered = parts[0] + "." + parts[1] + "." + tamperedSignature;

        assertFalse(jwtUtils.validateJwtToken(tampered));
    }

    @Test
    void generateAccessTokenFromClaims_reusesSubjectAndClaims() {
        User user = new User();
        user.setOauthUserId("oauth-id");
        user.setDisplayName("Display");
        user.setUsername("user123");
        user.setProfileImageUrl("https://example.com/a.png");
        user.setOauthProvider("x");
        user.setFollowersCount(42);

        String refresh = jwtUtils.generateRefreshToken(user, "earnlumens");
        Claims refreshClaims = jwtUtils.getAllClaimsFromToken(refresh);

        String access = jwtUtils.generateAccessTokenFromClaims(refreshClaims);
        Claims accessClaims = jwtUtils.getAllClaimsFromToken(access);

        assertEquals(refreshClaims.getSubject(), accessClaims.getSubject());
        assertEquals(refreshClaims.get("name"), accessClaims.get("name"));
        assertEquals(refreshClaims.get("username"), accessClaims.get("username"));
        assertEquals(refreshClaims.get("profile_image_url"), accessClaims.get("profile_image_url"));
        assertEquals(refreshClaims.get("oauth_provider"), accessClaims.get("oauth_provider"));
        assertEquals(((Number) refreshClaims.get("followers_count")).intValue(), ((Number) accessClaims.get("followers_count")).intValue());

        // access token uses jwtExpirationMs
        long accessDeltaMs = accessClaims.getExpiration().getTime() - accessClaims.getIssuedAt().getTime();
        assertTrue(accessDeltaMs >= 59_900 && accessDeltaMs <= 61_500, "access expiration delta out of expected range: " + accessDeltaMs);

        // refresh token uses jwtRefreshExpirationMs
        long refreshDeltaMs = refreshClaims.getExpiration().getTime() - refreshClaims.getIssuedAt().getTime();
        assertTrue(refreshDeltaMs >= 119_500 && refreshDeltaMs <= 121_500, "refresh expiration delta out of expected range: " + refreshDeltaMs);
    }

    // --- Token-type confusion guard (isAccessTokenShaped) ---

    @Test
    void isAccessTokenShaped_accessToken_returnsTrue() {
        ReflectionTestUtils.setField(jwtUtils, "jwtExpirationMs", 780_000);
        ReflectionTestUtils.setField(jwtUtils, "jwtRefreshExpirationMs", 1_814_400_000);

        User user = new User();
        user.setOauthUserId("oauth-id");
        user.setUsername("user123");
        user.setOauthProvider("x");

        String access = jwtUtils.generateJwtToken(user);
        Claims claims = jwtUtils.getAllClaimsFromToken(access);

        assertTrue(jwtUtils.isAccessTokenShaped(claims));
    }

    @Test
    void isAccessTokenShaped_refreshToken_returnsFalse() {
        ReflectionTestUtils.setField(jwtUtils, "jwtExpirationMs", 780_000);
        ReflectionTestUtils.setField(jwtUtils, "jwtRefreshExpirationMs", 1_814_400_000);

        User user = new User();
        user.setOauthUserId("oauth-id");
        user.setUsername("user123");
        user.setOauthProvider("x");

        // Refresh tokens carry the tenant_id claim — never valid as Bearer.
        String refresh = jwtUtils.generateRefreshToken(user, "acme");
        Claims claims = jwtUtils.getAllClaimsFromToken(refresh);

        assertFalse(jwtUtils.isAccessTokenShaped(claims));
    }

    @Test
    void isAccessTokenShaped_legacyLongLivedTokenWithoutTenantClaim_returnsFalse() {
        ReflectionTestUtils.setField(jwtUtils, "jwtExpirationMs", 780_000);

        // Simulates a legacy refresh token minted before the tenant_id
        // migration: no tenant claim, but a multi-week iat→exp span.
        java.util.Date now = new java.util.Date();
        String legacyRefresh = io.jsonwebtoken.Jwts.builder()
                .subject("oauth-id")
                .issuedAt(now)
                .expiration(new java.util.Date(now.getTime() + 1_814_400_000L))
                .signWith(jwtUtils.key())
                .compact();
        Claims claims = jwtUtils.getAllClaimsFromToken(legacyRefresh);

        assertFalse(jwtUtils.isAccessTokenShaped(claims));
    }

    @Test
    void familyRefreshToken_carriesFidJtiAndTheGivenExpiry() {
        User user = new User();
        user.setOauthUserId("oauth-id");
        user.setUsername("user123");
        Date exp = new Date((System.currentTimeMillis() / 1000 + 3_600) * 1000);

        Claims claims = jwtUtils.getAllClaimsFromToken(
                jwtUtils.generateRefreshToken(user, "acme", "fam-1", "jti-1", exp));

        assertEquals("fam-1", jwtUtils.getFamilyIdFromClaims(claims));
        assertEquals("jti-1", claims.getId());
        assertEquals("acme", jwtUtils.getTenantIdFromClaims(claims));
        assertEquals(exp, claims.getExpiration());
    }

    @Test
    void rotatedRefreshToken_keepsIdentityTenantAndAbsoluteExpiry_neverBearer() {
        ReflectionTestUtils.setField(jwtUtils, "jwtExpirationMs", 780_000);
        User user = new User();
        user.setOauthUserId("oauth-id");
        user.setDisplayName("Display");
        user.setUsername("user123");
        user.setOauthProvider("x");
        // Near the end of its life the span iat→exp is shorter than an access token's.
        Date exp = new Date((System.currentTimeMillis() / 1000 + 120) * 1000);
        Claims original = jwtUtils.getAllClaimsFromToken(
                jwtUtils.generateRefreshToken(user, "acme", "fam-1", "jti-1", exp));

        Claims rotated = jwtUtils.getAllClaimsFromToken(
                jwtUtils.generateRotatedRefreshToken(original, "fam-1", "jti-2"));

        assertEquals("oauth-id", rotated.getSubject());
        assertEquals("user123", rotated.get("username"));
        assertEquals("acme", jwtUtils.getTenantIdFromClaims(rotated));
        assertEquals("fam-1", jwtUtils.getFamilyIdFromClaims(rotated));
        assertEquals("jti-2", rotated.getId());
        assertEquals(exp, rotated.getExpiration());
        assertFalse(jwtUtils.isAccessTokenShaped(rotated));
    }

    @Test
    void legacyRefreshToken_hasNoFamilyId() {
        User user = new User();
        user.setOauthUserId("oauth-id");
        Claims claims = jwtUtils.getAllClaimsFromToken(jwtUtils.generateRefreshToken(user, "acme"));

        assertNull(jwtUtils.getFamilyIdFromClaims(claims));
        assertNull(claims.getId());
    }
}
