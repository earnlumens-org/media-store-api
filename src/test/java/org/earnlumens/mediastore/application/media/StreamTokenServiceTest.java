package org.earnlumens.mediastore.application.media;

import org.earnlumens.mediastore.domain.media.dto.response.StreamTokenResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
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
    private static final long TWO_HOURS = 7_200L;

    /** Deterministic 86-byte key constructed at runtime (512+ bits for HMAC-SHA512). */
    private static String testSecret() {
        return "0123456789abcdef".repeat(6).substring(0, 86);
    }

    private static StreamTokenService newService(String profile, String secret, Clock clock) {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles(profile);
        StreamTokenService service = new StreamTokenService(env, secret, "k1", TWO_HOURS, clock);
        service.validateConfiguration();
        return service;
    }

    private static String hmac(String algorithm, String secret, String signingInput) throws Exception {
        Mac mac = Mac.getInstance(algorithm);
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), algorithm));
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII)));
    }

    /** Signs an arbitrary payload the way the service does, to probe the verifier. */
    private static String sign(String secret, String payloadJson) throws Exception {
        String payloadB64 = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        return "v2." + payloadB64 + "." + hmac("HmacSHA512", secret, "v2." + payloadB64);
    }

    private static String payloadJson(String kid, String basis, long iat, long exp) {
        return "{\"v\":2,\"kid\":" + quote(kid) + ",\"tid\":\"750\",\"h\":\"750.earnlumens.org\",\"eid\":\""
                + ENTRY_ID + "\",\"r2\":\"private/media/750/" + ENTRY_ID + "/full/video.mp4\",\"hls\":null,"
                + "\"ct\":\"video/mp4\",\"ab\":" + quote(basis) + ",\"iat\":" + iat + ",\"exp\":" + exp + "}";
    }

    private static String quote(String value) {
        return value == null ? "null" : "\"" + value + "\"";
    }

    /**
     * The same payload, secret and MAC as the vector in cdn-worker's
     * {@code test/stream-token.test.js}: what this service signs is what the
     * worker verifies.
     */
    @Test
    void issueToken_producesTheV2VectorSharedWithTheCdnWorker() throws Exception {
        String secret = testSecret();
        StreamTokenService service = newService("prod", secret, FIXED_CLOCK);

        StreamTokenResponse resp = service.issueToken(
                "750",
                "750.EarnLumens.org:443",
                ENTRY_ID,
                "private/media/750/" + ENTRY_ID + "/full/video.mp4",
                "private/media/750/" + ENTRY_ID + "/hls",
                "video/mp4",
                StreamAccessBasis.ENTITLEMENT
        );

        assertTrue(resp.hlsReady());
        assertEquals("video/mp4", resp.contentType());
        assertEquals(FIXED_NOW.getEpochSecond() + TWO_HOURS, resp.expiresAt());

        String[] parts = resp.token().split("\\.", -1);
        assertEquals(3, parts.length);
        assertEquals("v2", parts[0]);

        // Deterministic compact JSON, in this order, with zero whitespace
        String json = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        String expectedJson = "{\"v\":2,\"kid\":\"k1\",\"tid\":\"750\",\"h\":\"750.earnlumens.org\",\"eid\":\""
                + ENTRY_ID + "\",\"r2\":\"private/media/750/" + ENTRY_ID + "/full/video.mp4\",\"hls\":\"private/media/750/"
                + ENTRY_ID + "/hls\",\"ct\":\"video/mp4\",\"ab\":\"ent\",\"iat\":1796000000,\"exp\":1796007200}";
        assertEquals(expectedJson, json);

        assertEquals(
                "MKgA4I72YYyHwAgWs3RWZToFMj_QEC8KEh_3-zeMvIWW3EwfdrBuceL6DW_TNcWxTJCWCTkHvCbPbUThNRiu1g",
                parts[2]);
        assertEquals(hmac("HmacSHA512", secret, "v2." + parts[1]), parts[2]);

        Optional<StreamTokenService.StreamTokenPayload> verified =
                service.verifyToken(resp.token(), ENTRY_ID, "750.earnlumens.org");
        assertTrue(verified.isPresent());
        assertEquals("750", verified.get().tid());
        assertEquals("750.earnlumens.org", verified.get().h());
        assertEquals("k1", verified.get().kid());
        assertEquals("ent", verified.get().ab());
        assertEquals(FIXED_NOW.getEpochSecond(), verified.get().iat());
    }

    @ParameterizedTest
    @EnumSource(StreamAccessBasis.class)
    void issueToken_recordsTheAccessBasis(StreamAccessBasis basis) {
        StreamTokenService service = newService("prod", testSecret(), FIXED_CLOCK);
        String token = service.issueToken(
                "750", "750.earnlumens.org", ENTRY_ID,
                "private/media/" + ENTRY_ID + "/audio.mp3", null, "audio/mpeg", basis
        ).token();

        assertEquals(basis.claim(),
                service.verifyToken(token, ENTRY_ID, "750.earnlumens.org").orElseThrow().ab());
    }

    @Test
    void token_livesTwoHours_andNotOneSecondMore() {
        String secret = testSecret();
        StreamTokenService issuer = newService("prod", secret, FIXED_CLOCK);
        StreamTokenResponse resp = issuer.issueToken(
                "750", "750.earnlumens.org", ENTRY_ID,
                "private/media/" + ENTRY_ID + "/video.mp4", null, "video/mp4", StreamAccessBasis.PUBLIC);
        assertEquals(FIXED_NOW.getEpochSecond() + TWO_HOURS, resp.expiresAt());

        StreamTokenService lastSecond = newService("prod", secret,
                Clock.fixed(FIXED_NOW.plusSeconds(TWO_HOURS - 1), ZoneOffset.UTC));
        assertTrue(lastSecond.verifyToken(resp.token(), ENTRY_ID, "750.earnlumens.org").isPresent());

        StreamTokenService atExpiry = newService("prod", secret,
                Clock.fixed(FIXED_NOW.plusSeconds(TWO_HOURS), ZoneOffset.UTC));
        assertTrue(atExpiry.verifyToken(resp.token(), ENTRY_ID, "750.earnlumens.org").isEmpty());
    }

    @Test
    void verifyToken_rejectsSingleBitFlipInSignatureOrPayload() {
        StreamTokenService service = newService("prod", testSecret(), FIXED_CLOCK);
        String token = service.issueToken(
                "earnlumens", "earnlumens.org", ENTRY_ID,
                "private/media/" + ENTRY_ID + "/audio.mp3", null, "audio/mpeg", StreamAccessBasis.PUBLIC
        ).token();

        String[] parts = token.split("\\.", -1);

        byte[] macBytes = Base64.getUrlDecoder().decode(parts[2]);
        macBytes[17] ^= 0x01;
        String forgedMac = Base64.getUrlEncoder().withoutPadding().encodeToString(macBytes);
        assertTrue(service.verifyToken("v2." + parts[1] + "." + forgedMac, ENTRY_ID, "earnlumens.org").isEmpty());

        byte[] payloadBytes = Base64.getUrlDecoder().decode(parts[1]);
        payloadBytes[5] ^= 0x01;
        String forgedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(payloadBytes);
        assertTrue(service.verifyToken("v2." + forgedPayload + "." + parts[2], ENTRY_ID, "earnlumens.org").isEmpty());
    }

    @Test
    void verifyToken_rejectsHmacSha256Signature_theRetiredV1Format_andUnknownVersions() throws Exception {
        String secret = testSecret();
        StreamTokenService service = newService("prod", secret, FIXED_CLOCK);
        String token = service.issueToken(
                "earnlumens", "earnlumens.org", ENTRY_ID,
                "private/media/" + ENTRY_ID + "/video.mp4", null, "video/mp4", StreamAccessBasis.PUBLIC
        ).token();
        String[] parts = token.split("\\.", -1);
        assertTrue(service.verifyToken(token, ENTRY_ID, "earnlumens.org").isPresent());

        // Another version prefix over the same payload and MAC
        assertTrue(service.verifyToken("v1." + parts[1] + "." + parts[2], ENTRY_ID, "earnlumens.org").isEmpty());
        assertTrue(service.verifyToken("v3." + parts[1] + "." + parts[2], ENTRY_ID, "earnlumens.org").isEmpty());

        // A correctly signed token in the retired v1 format
        String v1Json = "{\"v\":1,\"tid\":\"earnlumens\",\"h\":\"earnlumens.org\",\"eid\":\"" + ENTRY_ID
                + "\",\"r2\":\"private/media/" + ENTRY_ID + "/video.mp4\",\"hls\":null,\"ct\":\"video/mp4\",\"exp\":"
                + (FIXED_NOW.getEpochSecond() + 3_600L) + "}";
        String v1B64 = Base64.getUrlEncoder().withoutPadding().encodeToString(v1Json.getBytes(StandardCharsets.UTF_8));
        String v1Token = "v1." + v1B64 + "." + hmac("HmacSHA512", secret, "v1." + v1B64);
        assertTrue(service.verifyToken(v1Token, ENTRY_ID, "earnlumens.org").isEmpty());

        // Signed with HMAC-SHA256 using the exact same secret
        String mac256 = hmac("HmacSHA256", secret, "v2." + parts[1]);
        assertTrue(service.verifyToken("v2." + parts[1] + "." + mac256, ENTRY_ID, "earnlumens.org").isEmpty());
    }

    @Test
    void verifyToken_rejectsCorrectlySignedPayloadsThatBreakTheV2Rules() throws Exception {
        String secret = testSecret();
        StreamTokenService service = newService("prod", secret, FIXED_CLOCK);
        long now = FIXED_NOW.getEpochSecond();

        String valid = sign(secret, payloadJson("k1", "arc", now, now + TWO_HOURS));
        assertTrue(service.verifyToken(valid, ENTRY_ID, "750.earnlumens.org").isPresent());

        // Lifetime longer than 2 h
        assertTrue(service.verifyToken(sign(secret, payloadJson("k1", "ent", now, now + TWO_HOURS + 1)),
                ENTRY_ID, "750.earnlumens.org").isEmpty());
        // Issued in the future
        assertTrue(service.verifyToken(sign(secret, payloadJson("k1", "ent", now + 600, now + 3_600)),
                ENTRY_ID, "750.earnlumens.org").isEmpty());
        // Unknown or missing access basis
        assertTrue(service.verifyToken(sign(secret, payloadJson("k1", "draft", now, now + 600)),
                ENTRY_ID, "750.earnlumens.org").isEmpty());
        assertTrue(service.verifyToken(sign(secret, payloadJson("k1", null, now, now + 600)),
                ENTRY_ID, "750.earnlumens.org").isEmpty());
        // Missing or malformed key id
        assertTrue(service.verifyToken(sign(secret, payloadJson(null, "ent", now, now + 600)),
                ENTRY_ID, "750.earnlumens.org").isEmpty());
        assertTrue(service.verifyToken(sign(secret, payloadJson("k 1", "ent", now, now + 600)),
                ENTRY_ID, "750.earnlumens.org").isEmpty());
    }

    @Test
    void verifyToken_rejectsExpiredEntryMismatchAndTenantHostMismatch() {
        String secret = testSecret();
        StreamTokenService issuer = newService("prod", secret, FIXED_CLOCK);
        String token = issuer.issueToken(
                "750", "750.earnlumens.org", ENTRY_ID,
                "private/media/" + ENTRY_ID + "/video.mp4", null, "video/mp4", StreamAccessBasis.ENTITLEMENT
        ).token();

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
                "private/media/" + ENTRY_ID + "/video.mp4", null, "video/mp4", StreamAccessBasis.PUBLIC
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
                "private/media/" + ENTRY_ID + "/video.mp4", null, "video/mp4", StreamAccessBasis.PUBLIC
        ).token();
        assertEquals("localhost", prodService.verifyToken(prodToken, ENTRY_ID, "localhost").orElseThrow().h());
    }

    @Test
    void validateConfiguration_failsFastInProdOnMissingOrShortSecret() {
        MockEnvironment prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod");

        StreamTokenService missingSecret = new StreamTokenService(prodEnv, "", "k1", TWO_HOURS, FIXED_CLOCK);
        assertThrows(IllegalStateException.class, missingSecret::validateConfiguration);

        StreamTokenService shortSecret = new StreamTokenService(
                prodEnv, "short-secret-under-64-bytes", "k1", TWO_HOURS, FIXED_CLOCK);
        assertThrows(IllegalStateException.class, shortSecret::validateConfiguration);
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, -1L, 7_201L, 14_400L, 43_200L})
    void validateConfiguration_refusesALifetimeOutsideOneSecondToTwoHours(long ttlSeconds) {
        MockEnvironment prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod");
        StreamTokenService service = new StreamTokenService(prodEnv, testSecret(), "k1", ttlSeconds, FIXED_CLOCK);
        assertThrows(IllegalStateException.class, service::validateConfiguration);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "k 1", "k/1", "this-key-identifier-is-longer-than-32-chars"})
    void validateConfiguration_refusesAMalformedKeyId(String keyId) {
        MockEnvironment prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod");
        StreamTokenService service = new StreamTokenService(prodEnv, testSecret(), keyId, TWO_HOURS, FIXED_CLOCK);
        assertThrows(IllegalStateException.class, service::validateConfiguration);
    }
}
