package org.earnlumens.mediastore.domain.auth.model;

import java.time.Instant;

/**
 * Server-side state of one refresh-token family: every refresh token that
 * descends (by rotation) from a single login. Only identifiers are stored,
 * never the tokens themselves.
 *
 * @param currentJti  the only jti that may be rotated
 * @param previousJti the jti superseded by the last rotation; accepted for a
 *                    short grace window to absorb concurrent tab refreshes
 * @param expiresAt   absolute expiry of the family (= refresh-token {@code exp});
 *                    drives the TTL index
 */
public record RefreshTokenFamily(
        String id,
        String tenantId,
        String userId,
        String currentJti,
        String previousJti,
        Instant rotatedAt,
        boolean revoked,
        String revokedReason,
        Instant createdAt,
        Instant expiresAt
) {
}
