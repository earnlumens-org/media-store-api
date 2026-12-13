package org.earnlumens.mediastore.application.media;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import jakarta.annotation.PostConstruct;
import tools.jackson.databind.ObjectMapper;
import org.earnlumens.mediastore.domain.media.dto.response.StreamTokenResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Issues and verifies post-quantum-aligned stream tokens ({@code HMAC-SHA512},
 * CNSA 2.0 / NIST Category 5) used by {@code cdn-worker} to serve HLS and
 * direct media streams to cookie-less receivers (Google Chromecast and Apple AirPlay).
 *
 * <p>Token wire format (crypto-agile {@code v2.} prefix):
 * <pre>v2.&lt;payloadBase64UrlNoPadding&gt;.&lt;hmacSha512Base64UrlNoPadding&gt;</pre>
 * The payload records when the token was issued ({@code iat}), the key that
 * signed it ({@code kid}) and why it was granted ({@code ab}). A token lives
 * 2 hours at most; the client asks for a new one before it expires, and each
 * request is evaluated again.
 */
@Service
public class StreamTokenService {

    private static final Logger logger = LoggerFactory.getLogger(StreamTokenService.class);

    public static final String VERSION_PREFIX = "v2";
    private static final int PAYLOAD_VERSION = 2;
    /** Upper bound of a token's lifetime; {@code cdn-worker} enforces the same value. */
    public static final long MAX_TTL_SECONDS = 7_200L;
    private static final Pattern KEY_ID = Pattern.compile("^[A-Za-z0-9_-]{1,32}$");
    private static final String HMAC_ALGORITHM = "HmacSHA512";
    private static final int MIN_SECRET_BYTES = 64; // 512 bits
    private static final int HMAC_SHA512_BYTES = 64;
    private static final int MAX_TOKEN_LENGTH = 1024;
    private static final long CLOCK_SKEW_SECONDS = 60L;
    private static final Pattern BASE64URL_SEGMENT = Pattern.compile("^[A-Za-z0-9_-]+$");

    /**
     * Local/dev request hosts that map to {@code "h": "*"} outside {@code prod}
     * so a local SPA ({@code localhost:3000}) can hand off URLs against
     * {@code cdn-dev.earnlumens.org} without host mismatch. Never used in {@code prod}.
     */
    private static final Set<String> DEV_WILDCARD_HOSTS = Set.of(
            "localhost",
            "127.0.0.1",
            "localhost.dv",
            "api-dev.earnlumens.org"
    );

    @JsonPropertyOrder({"v", "kid", "tid", "h", "eid", "r2", "hls", "ct", "ab", "iat", "exp"})
    public record StreamTokenPayload(
            int v,
            String kid,
            String tid,
            String h,
            String eid,
            String r2,
            String hls,
            String ct,
            String ab,
            long iat,
            long exp
    ) {}

    private final Environment environment;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    private String streamTokenSecret;
    private final String keyId;
    private final long ttlSeconds;
    private volatile byte[] secretKeyBytes;

    @Autowired
    public StreamTokenService(
            Environment environment,
            @Value("${mediastore.sec.streamTokenSecret:}") String streamTokenSecret,
            @Value("${mediastore.sec.streamTokenKeyId:k1}") String keyId,
            @Value("${mediastore.sec.streamTokenTtlSeconds:7200}") long ttlSeconds
    ) {
        this(environment, streamTokenSecret, keyId, ttlSeconds, Clock.systemUTC());
    }

    public StreamTokenService(
            Environment environment,
            String streamTokenSecret,
            String keyId,
            long ttlSeconds,
            Clock clock
    ) {
        this.environment = environment;
        this.streamTokenSecret = streamTokenSecret;
        this.keyId = keyId;
        this.ttlSeconds = ttlSeconds;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.objectMapper = new ObjectMapper();
    }

    @PostConstruct
    public void validateConfiguration() {
        if (ttlSeconds <= 0 || ttlSeconds > MAX_TTL_SECONDS) {
            throw new IllegalStateException(
                    "mediastore.sec.streamTokenTtlSeconds must be between 1 and " + MAX_TTL_SECONDS
                            + ", got " + ttlSeconds);
        }
        if (keyId == null || !KEY_ID.matcher(keyId).matches()) {
            throw new IllegalStateException(
                    "mediastore.sec.streamTokenKeyId must match " + KEY_ID.pattern());
        }

        boolean prod = isProdProfile();
        if (streamTokenSecret == null || streamTokenSecret.isBlank()) {
            if (prod) {
                throw new IllegalStateException("mediastore.sec.streamTokenSecret must be configured in prod");
            }
            byte[] ephemeral = new byte[MIN_SECRET_BYTES];
            new SecureRandom().nextBytes(ephemeral);
            String generated = Base64.getUrlEncoder().withoutPadding().encodeToString(ephemeral);
            this.secretKeyBytes = generated.getBytes(StandardCharsets.UTF_8);
            logger.warn("mediastore.sec.streamTokenSecret is empty in non-prod profile; using ephemeral in-memory key");
            return;
        }

        byte[] rawBytes = streamTokenSecret.getBytes(StandardCharsets.UTF_8);
        if (rawBytes.length < MIN_SECRET_BYTES) {
            throw new IllegalStateException(
                    "mediastore.sec.streamTokenSecret must be at least 64 bytes (512 bits) for HMAC-SHA512");
        }
        this.secretKeyBytes = rawBytes;
    }

    /** Lifetime of every issued token, in seconds. */
    public long ttlSeconds() {
        return ttlSeconds;
    }

    /**
     * Mints a signed {@code v2.} stream token bound to {@code tenantId},
     * {@code visitorHost}, {@code entryId}, the authorized asset keys and the
     * basis on which access was granted.
     */
    public StreamTokenResponse issueToken(
            String tenantId,
            String visitorHost,
            String entryId,
            String r2Key,
            String hlsR2Prefix,
            String contentType,
            StreamAccessBasis basis
    ) {
        Objects.requireNonNull(basis, "basis must not be null");
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId is required");
        }
        if (entryId == null || entryId.isBlank()) {
            throw new IllegalArgumentException("entryId is required");
        }
        String normalizedHost = normalizeHost(visitorHost);
        if (normalizedHost.isEmpty()) {
            throw new IllegalArgumentException("visitorHost is required");
        }

        String hostClaim = (!isProdProfile() && DEV_WILDCARD_HOSTS.contains(normalizedHost))
                ? "*"
                : normalizedHost;

        long issuedAt = clock.instant().getEpochSecond();
        long expiresAt = issuedAt + ttlSeconds;
        boolean hlsReady = hlsR2Prefix != null && !hlsR2Prefix.isBlank();

        StreamTokenPayload payload = new StreamTokenPayload(
                PAYLOAD_VERSION,
                keyId,
                tenantId,
                hostClaim,
                entryId,
                r2Key,
                hlsReady ? hlsR2Prefix : null,
                contentType,
                basis.claim(),
                issuedAt,
                expiresAt
        );

        try {
            byte[] jsonBytes = objectMapper.writeValueAsBytes(payload);
            String payloadB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(jsonBytes);
            String signingInput = VERSION_PREFIX + "." + payloadB64;
            byte[] macBytes = computeHmacSha512(signingInput.getBytes(StandardCharsets.US_ASCII));
            String macB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(macBytes);
            String token = signingInput + "." + macB64;

            return new StreamTokenResponse(token, hlsReady, contentType, expiresAt);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to sign stream token", e);
        }
    }

    /**
     * Verifies a {@code v2.} stream token in constant time using
     * {@link MessageDigest#isEqual(byte[], byte[])} and validates claims, with
     * the same rules {@code cdn-worker} applies.
     */
    public Optional<StreamTokenPayload> verifyToken(String token, String expectedEntryId, String requestHost) {
        if (token == null || token.isEmpty() || token.length() > MAX_TOKEN_LENGTH) {
            return Optional.empty();
        }

        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || !VERSION_PREFIX.equals(parts[0])) {
            return Optional.empty();
        }

        String payloadB64 = parts[1];
        String macB64 = parts[2];
        if (!BASE64URL_SEGMENT.matcher(payloadB64).matches()
                || !BASE64URL_SEGMENT.matcher(macB64).matches()) {
            return Optional.empty();
        }

        byte[] providedMac;
        byte[] payloadBytes;
        try {
            providedMac = Base64.getUrlDecoder().decode(macB64);
            payloadBytes = Base64.getUrlDecoder().decode(payloadB64);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }

        Base64.Encoder canonicalEncoder = Base64.getUrlEncoder().withoutPadding();
        if (!canonicalEncoder.encodeToString(providedMac).equals(macB64)
                || !canonicalEncoder.encodeToString(payloadBytes).equals(payloadB64)) {
            return Optional.empty();
        }

        if (providedMac.length != HMAC_SHA512_BYTES) {
            return Optional.empty();
        }

        String signingInput = VERSION_PREFIX + "." + payloadB64;
        byte[] expectedMac = computeHmacSha512(signingInput.getBytes(StandardCharsets.US_ASCII));
        if (!MessageDigest.isEqual(expectedMac, providedMac)) {
            return Optional.empty();
        }

        StreamTokenPayload payload;
        try {
            payload = objectMapper.readValue(payloadBytes, StreamTokenPayload.class);
        } catch (Exception e) {
            return Optional.empty();
        }

        if (payload == null || payload.v() != PAYLOAD_VERSION) {
            return Optional.empty();
        }
        long nowSec = clock.instant().getEpochSecond();
        if (payload.exp() <= nowSec) {
            return Optional.empty();
        }
        if (payload.iat() > nowSec + CLOCK_SKEW_SECONDS
                || payload.exp() - payload.iat() > MAX_TTL_SECONDS
                || payload.kid() == null || !KEY_ID.matcher(payload.kid()).matches()
                || !isKnownBasis(payload.ab())) {
            return Optional.empty();
        }
        if (expectedEntryId == null || !expectedEntryId.equals(payload.eid())) {
            return Optional.empty();
        }

        String normalizedHost = normalizeHost(requestHost);
        if (payload.h() == null || payload.h().isEmpty() || normalizedHost.isEmpty()) {
            return Optional.empty();
        }
        if (isProdProfile()) {
            if ("*".equals(payload.h()) || !payload.h().equals(normalizedHost)) {
                return Optional.empty();
            }
        } else {
            if (!"*".equals(payload.h()) && !payload.h().equals(normalizedHost)) {
                return Optional.empty();
            }
        }

        return Optional.of(payload);
    }

    private static boolean isKnownBasis(String claim) {
        for (StreamAccessBasis basis : StreamAccessBasis.values()) {
            if (basis.claim().equals(claim)) {
                return true;
            }
        }
        return false;
    }

    static String normalizeHost(String host) {
        if (host == null) {
            return "";
        }
        String trimmed = host.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        int colon = trimmed.indexOf(':');
        String withoutPort = colon >= 0 ? trimmed.substring(0, colon) : trimmed;
        return withoutPort.toLowerCase(Locale.ROOT);
    }

    private boolean isProdProfile() {
        return environment != null && environment.acceptsProfiles(Profiles.of("prod"));
    }

    private byte[] computeHmacSha512(byte[] data) {
        byte[] key = this.secretKeyBytes;
        if (key == null) {
            validateConfiguration();
            key = this.secretKeyBytes;
        }
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(key, HMAC_ALGORITHM));
            return mac.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA512 unavailable", e);
        }
    }
}
