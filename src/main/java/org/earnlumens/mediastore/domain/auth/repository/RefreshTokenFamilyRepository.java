package org.earnlumens.mediastore.domain.auth.repository;

import org.earnlumens.mediastore.domain.auth.model.RefreshTokenFamily;

import java.time.Instant;
import java.util.Optional;

public interface RefreshTokenFamilyRepository {

    void insert(String tenantId, String userId, String familyId, String jti, Instant createdAt, Instant expiresAt);

    /** Inserts the family only if no document with the same id exists yet. */
    void insertIfAbsent(String tenantId, String userId, String familyId, String jti,
                        Instant createdAt, Instant expiresAt);

    /**
     * Atomically moves {@code currentJti} from {@code expectedJti} to
     * {@code newJti} (and {@code previousJti} to {@code expectedJti}).
     * Succeeds only for a non-revoked family owned by tenant + user.
     *
     * @return {@code true} if this call performed the rotation
     */
    boolean compareAndRotate(String familyId, String tenantId, String userId,
                             String expectedJti, String newJti, Instant rotatedAt);

    Optional<RefreshTokenFamily> findById(String tenantId, String familyId);

    void revoke(String familyId, String tenantId, String userId, String reason, Instant revokedAt);
}
