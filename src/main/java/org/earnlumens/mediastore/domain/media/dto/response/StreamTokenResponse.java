package org.earnlumens.mediastore.domain.media.dto.response;

/**
 * Response returned by {@code POST /api/media/stream-tokens/{entryId}} for
 * stateless remote playback handoff (Google Chromecast / Apple AirPlay).
 */
public record StreamTokenResponse(
        String token,
        boolean hlsReady,
        String contentType,
        long expiresAt
) {}
