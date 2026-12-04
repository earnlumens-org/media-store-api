package org.earnlumens.mediastore.application.media;

import org.earnlumens.mediastore.domain.media.dto.response.StreamTokenResponse;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class StreamTokenServiceTest {

    private static final String ENTRY_ID = "a1b2c3d4e5f60718293a4b5c";
    private static final Instant FIXED_NOW = Instant.ofEpochSecond(1_796_000_000L);
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    /** Deterministic 86-byte key constructed at runtime (512+ bits for HMAC-SHA512). */
    private static String testSecret() {
        return "0123456789abcdef".repeat(6).substring(0, 86);
    }

    private static StreamTokenService newService(String profile, String secret, Clock clock) {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles(profile);
        StreamTokenService service = new StreamTokenService(env, secret, 14_400L, 43_200L, clock);
        service.validateConfiguration();
        return service;
    }

    @Test
    void issueAndVerify_producesDeterministicV1HmacSha512Vector() throws Exception {
        String secret = testSecret();
        StreamTokenService service = newService("prod", secret, FIXED_CLOCK);

        StreamTokenResponse resp = service.issueToken(
                "750",
                "750.EarnLumens.org:443",
                ENTRY_ID,
                "private/media/" + ENTRY_ID + "/video.mp4",
                "public/media/" + ENTRY_ID + "/hls",
                "video/mp4",
                600
        );

        assertTrue(resp.hlsReady());
        assertEquals("video/mp4", resp.contentType());
        // 600 * 2 + 3600 = 4800 -> clamped to minTtl 14400
        assertEquals(FIXED_NOW.getEpochSecond() + 14_400L, resp.expiresAt());

        String[] parts = resp.token().split("\\.", -1);
        assertEquals(3, parts.length);
        assertEquals("v1", parts[0]);
        assertEquals(86, parts[2].length(), "HMAC-SHA512 base64url without padding must be 86 chars");

        // Verify deterministic compact JSON order with zero whitespace
        String json = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        String expectedJson = "{\"v\":1,\"tid\":\"750\",\"h\":\"750.earnlumens.org\",\"eid\":\"" + ENTRY_ID
                + "\",\"r2\":\"private/media/" + ENTRY_ID + "/video.mp4\",\"hls\":\"public/media/"
                + ENTRY_ID + "/hls\",\"ct\":\"video/mp4\",\"exp\":1796014400}";
        assertEquals(expectedJson, json);

        // Independent HMAC-SHA512 vector verification
        Mac mac = Mac.getInstance("HmacSHA512");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA512"));
        byte[] expectedMac = mac.doFinal(("v1." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        assertArrayEquals(expectedMac, Base64.getUrlDecoder().decode(parts[2]));

        // Round-trip verification succeeds on matching host
        Optional<StreamTokenService.StreamTokenPayload> verified =
                service.verifyToken(resp.token(), ENTRY_ID, "750.earnlumens.org");
        assertTrue(verified.isPresent());
        assertEquals("750", verified.get().tid());
        assertEquals("750.earnlumens.org", verified.get().h());
    }

    @Test
    void verifyToken_rejectsSingleBitFlipInSignatureOrPayload() {
        StreamTokenService service = newService("prod", testSecret(), FIXED_CLOCK);
        String token = service.issueToken(
                "earnlumens", "earnlumens.org", ENTRY_ID,
                "private/media/" + ENTRY_ID + "/audio.mp3", null, "audio/mpeg", null
        ).token();

        String[] parts = token.split("\\.", -1);

        // Flip 1 bit in MAC bytes
        byte[] macBytes = Base64.getUrlDecoder().decode(parts[2]);
        macBytes[17] ^= 0x01;
        String forgedMac = Base64.getUrlEncoder().withoutPadding().encodeToString(macBytes);
        assertTrue(service.verifyToken("v1." + parts[1] + "." + forgedMac, ENTRY_ID, "earnlumens.org").isEmpty());

        // Flip 1 bit in payload bytes
        byte[] payloadBytes = Base64.getUrlDecoder().decode(parts[1]);
        payloadBytes[5] ^= 0x01;
        String forgedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(payloadBytes);
        assertTrue(service.verifyToken("v1." + forgedPayload + "." + parts[2], ENTRY_ID, "earnlumens.org").isEmpty());
    }

    @Test
    void verifyToken_rejectsHmacSha256SignatureAndUnknownVersionPrefix() throws Exception {
        String secret = testSecret();
        StreamTokenService service = newService("prod", secret, FIXED_CLOCK);
        String token = service.issueToken(
                "earnlumens", "earnlumens.org", ENTRY_ID,
                "private/media/" + ENTRY_ID + "/video.mp4", null, "video/mp4", 120
        ).token();
        String[] parts = token.split("\\.", -1);

        // Unknown version v2.
        assertTrue(service.verifyToken("v2." + parts[1] + "." + parts[2], ENTRY_ID, "earnlumens.org").isEmpty());

        // Signed with HMAC-SHA256 using the exact same secret -> rejected
        Mac sha256 = Mac.getInstance("HmacSHA256");
        sha256.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String mac256 = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(sha256.doFinal(("v1." + parts[1]).getBytes(StandardCharsets.US_ASCII)));
        assertTrue(service.verifyToken("v1." + parts[1] + "." + mac256, ENTRY_ID, "earnlumens.org").isEmpty());
    }

    @Test
    void verifyToken_rejectsExpiredEntryMismatchAndTenantHostMismatch() {
        String secret = testSecret();
        StreamTokenService issuer = newService("prod", secret, FIXED_CLOCK);
        String token = issuer.issueToken(
                "750", "750.earnlumens.org", ENTRY_ID,
                "private/media/" + ENTRY_ID + "/video.mp4", null, "video/mp4", 100
        ).token();

        // Expired at exact exp boundary
        Clock afterExpiry = Clock.fixed(FIXED_NOW.plusSeconds(14_400L), ZoneOffset.UTC);
        StreamTokenService expiredVerifier = newService("prod", secret, afterExpiry);
        assertTrue(expiredVerifier.verifyToken(token, ENTRY_ID, "750.earnlumens.org").isEmpty());

        // Different entryId
        assertTrue(issuer.verifyToken(token, "ffffffffffffffffffffffff", "750.earnlumens.org").isEmpty());

        // Different tenant host
        assertTrue(issuer.verifyToken(token, ENTRY_ID, "acme.earnlumens.org").isEmpty());
    }

    @Test
    void hostWildcard_allowedInDevForLocalHosts_rejectedInProd() {
        String secret = testSecret();
        StreamTokenService devService = newService("dev", secret, FIXED_CLOCK);
        StreamTokenService prodService = newService("prod", secret, FIXED_CLOCK);

        String devLocalToken = devService.issueToken(
                "earnlumens", "localhost", ENTRY_ID,
                "private/media/" + ENTRY_ID + "/video.mp4", null, "video/mp4", null
        ).token();

        // Dev accepts wildcard token on cdn-dev.earnlumens.org
        Optional<StreamTokenService.StreamTokenPayload> devVerified =
                devService.verifyToken(devLocalToken, ENTRY_ID, "cdn-dev.earnlumens.org");
        assertTrue(devVerified.isPresent());
        assertEquals("*", devVerified.get().h());

        // Prod strictly rejects wildcard "h": "*" even with valid signature
        assertTrue(prodService.verifyToken(devLocalToken, ENTRY_ID, "cdn-dev.earnlumens.org").isEmpty());
        assertTrue(prodService.verifyToken(devLocalToken, ENTRY_ID, "*").isEmpty());

        // Prod never emits "*" even if visitorHost is localhost
        String prodToken = prodService.issueToken(
                "earnlumens", "localhost", ENTRY_ID,
                "private/media/" + ENTRY_ID + "/video.mp4", null, "video/mp4", null
        ).token();
        assertEquals("localhost", prodService.verifyToken(prodToken, ENTRY_ID, "localhost").orElseThrow().h());
    }

    @Test
    void computeTtlSeconds_clampsBetweenMinAndMax() {
        StreamTokenService service = newService("prod", testSecret(), FIXED_CLOCK);
        assertEquals(14_400L, service.computeTtlSeconds(null));
        assertEquals(14_400L, service.computeTtlSeconds(0));
        assertEquals(14_400L, service.computeTtlSeconds(1_800)); // 1800*2+3600 = 7200 -> 14400
        assertEquals(23_600L, service.computeTtlSeconds(10_000)); // 10000*2+3600 = 23600
        assertEquals(43_200L, service.computeTtlSeconds(30_000)); // 30000*2+3600 = 63600 -> 43200
    }

    @Test
    void validateConfiguration_failsFastInProdOnMissingOrShortSecret() {
        MockEnvironment prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod");

        StreamTokenService missingSecret = new StreamTokenService(prodEnv, "", 14_400L, 43_200L, FIXED_CLOCK);
        assertThrows(IllegalStateException.class, missingSecret::validateConfiguration);

        StreamTokenService shortSecret = new StreamTokenService(prodEnv, "short-secret-under-64-bytes", 14_400L, 43_200L, FIXED_CLOCK);
        assertThrows(IllegalStateException.class, shortSecret::validateConfiguration);
    }
}
