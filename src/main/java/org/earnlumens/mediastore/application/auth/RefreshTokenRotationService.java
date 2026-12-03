package org.earnlumens.mediastore.application.auth;

import org.earnlumens.mediastore.domain.auth.model.RefreshTokenFamily;
import org.earnlumens.mediastore.domain.auth.repository.RefreshTokenFamilyRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

/**
 * Refresh-token rotation with reuse detection (docs/AUTH.md §"Rotation").
 * <p>
 * Every login starts a <b>family</b>; each refresh token carries the family id
 * ({@code fid}) and its own {@code jti}. Only the family's current jti can be
 * rotated. Presenting a superseded jti outside {@link #REUSE_GRACE} means two
 * parties hold tokens of the same family, so the whole family is revoked.
 * <p>
 * Tokens minted before rotation existed carry neither claim. They are adopted
 * on first refresh into a family keyed by the SHA-256 of the token
 * ({@link #legacyFamilyId}) with jti {@value #LEGACY_JTI}, so they work exactly
 * once and are then subject to the same reuse detection.
 */
@Service
public class RefreshTokenRotationService {

    private static final Logger log = LoggerFactory.getLogger(RefreshTokenRotationService.class);

    /** Window in which the just-superseded jti is still accepted (concurrent tabs). */
    public static final Duration REUSE_GRACE = Duration.ofSeconds(10);
    public static final String LEGACY_JTI = "legacy";
    static final String LEGACY_FAMILY_PREFIX = "legacy-";

    public enum Outcome {
        /** This request rotated the token; a new refresh cookie must be issued. */
        ROTATED,
        /** Superseded jti inside the grace window; mint an access token, no new cookie. */
        GRACE,
        /** Family unknown, revoked, or not owned by this tenant/user. */
        REJECTED,
        /** A superseded jti was replayed; the family has just been revoked. */
        REUSE_DETECTED
    }

    public record Rotation(Outcome outcome, String familyId, String jti) {
        static Rotation of(Outcome outcome) {
            return new Rotation(outcome, null, null);
        }
    }

    public record FamilyIds(String familyId, String jti) {
    }

    private final RefreshTokenFamilyRepository repository;
    private final boolean enabled;
    private final Clock clock;

    @Autowired
    public RefreshTokenRotationService(RefreshTokenFamilyRepository repository,
                                       @Value("${mediastore.auth.refreshRotation:true}") boolean enabled) {
        this(repository, enabled, Clock.systemUTC());
    }

    public RefreshTokenRotationService(RefreshTokenFamilyRepository repository, boolean enabled, Clock clock) {
        this.repository = repository;
        this.enabled = enabled;
        this.clock = clock;
    }

    /** {@code false} = rollback mode: stateless refresh tokens exactly as before rotation existed. */
    public boolean isEnabled() {
        return enabled;
    }

    public FamilyIds startFamily(String tenantId, String userId, Instant expiresAt) {
        String familyId = UUID.randomUUID().toString();
        String jti = UUID.randomUUID().toString();
        Instant now = clock.instant();
        repository.insert(tenantId, userId, familyId, jti, now, expiresAt);
        return new FamilyIds(familyId, jti);
    }

    /**
     * @param familyId {@code fid} claim, or {@code null} for a legacy token
     * @param jti      {@code jti} claim, or {@code null} for a legacy token
     * @param rawToken the presented token; only hashed, and only for legacy tokens
     */
    public Rotation rotate(String tenantId, String userId, String familyId, String jti,
                           String rawToken, Instant expiresAt) {
        Instant now = clock.instant();
        if (familyId == null) {
            familyId = legacyFamilyId(rawToken);
            jti = LEGACY_JTI;
            repository.insertIfAbsent(tenantId, userId, familyId, LEGACY_JTI, now, expiresAt);
        } else if (jti == null) {
            return Rotation.of(Outcome.REJECTED);
        }

        String newJti = UUID.randomUUID().toString();
        if (repository.compareAndRotate(familyId, tenantId, userId, jti, newJti, now)) {
            return new Rotation(Outcome.ROTATED, familyId, newJti);
        }

        Optional<RefreshTokenFamily> found = repository.findById(tenantId, familyId);
        if (found.isEmpty() || !ownedBy(found.get(), tenantId, userId) || found.get().revoked()) {
            return Rotation.of(Outcome.REJECTED);
        }
        RefreshTokenFamily family = found.get();
        if (jti.equals(family.currentJti())) {
            // CAS and read disagree (not expected); refuse without revoking.
            return Rotation.of(Outcome.REJECTED);
        }
        if (withinGrace(family, jti, now)) {
            return new Rotation(Outcome.GRACE, familyId, family.currentJti());
        }

        repository.revoke(familyId, tenantId, userId, "reuse", now);
        log.warn("[Auth] Refresh token reuse detected; revoked family {} (tenant={}, user={})",
                shortId(familyId), tenantId, userId);
        return Rotation.of(Outcome.REUSE_DETECTED);
    }

    /**
     * Read-only variant of {@link #rotate} for endpoints that authenticate with
     * the refresh cookie without rotating it (media entitlements).
     */
    public boolean isUsable(String tenantId, String userId, String familyId, String jti, String rawToken) {
        boolean legacy = familyId == null;
        if (legacy) {
            familyId = legacyFamilyId(rawToken);
            jti = LEGACY_JTI;
        } else if (jti == null) {
            return false;
        }
        Optional<RefreshTokenFamily> found = repository.findById(tenantId, familyId);
        if (found.isEmpty()) {
            // A legacy token that has never been rotated is still valid as-is.
            return legacy;
        }
        RefreshTokenFamily family = found.get();
        if (family.revoked() || !ownedBy(family, tenantId, userId)) {
            return false;
        }
        return jti.equals(family.currentJti()) || withinGrace(family, jti, clock.instant());
    }

    /** Logout: kills the family so neither this token nor any sibling can be refreshed again. */
    public void revoke(String tenantId, String userId, String familyId, String rawToken, Instant expiresAt) {
        Instant now = clock.instant();
        if (familyId == null) {
            familyId = legacyFamilyId(rawToken);
            // Materialise the legacy family so the revocation survives (a missing doc means "never rotated").
            repository.insertIfAbsent(tenantId, userId, familyId, LEGACY_JTI, now, expiresAt);
        }
        repository.revoke(familyId, tenantId, userId, "logout", now);
    }

    static String legacyFamilyId(String rawToken) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(rawToken.getBytes(StandardCharsets.UTF_8));
            return LEGACY_FAMILY_PREFIX + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static boolean ownedBy(RefreshTokenFamily family, String tenantId, String userId) {
        return family.tenantId() != null && family.tenantId().equals(tenantId)
                && family.userId() != null && family.userId().equals(userId);
    }

    private static boolean withinGrace(RefreshTokenFamily family, String jti, Instant now) {
        return jti.equals(family.previousJti())
                && family.rotatedAt() != null
                && !now.isAfter(family.rotatedAt().plus(REUSE_GRACE));
    }

    private static String shortId(String familyId) {
        return familyId.length() > 16 ? familyId.substring(0, 16) + "…" : familyId;
    }
}
