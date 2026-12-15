package org.earnlumens.mediastore.web.media;

import jakarta.servlet.http.HttpServletRequest;
import org.earnlumens.mediastore.application.media.AccessDecision;
import org.earnlumens.mediastore.application.media.MediaEntitlementService;
import org.earnlumens.mediastore.application.media.StreamTokenService;
import org.earnlumens.mediastore.domain.media.dto.response.MediaEntitlementResponse;
import org.earnlumens.mediastore.domain.media.dto.response.StreamTokenResponse;
import org.earnlumens.mediastore.infrastructure.tenant.TenantResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Mints 2-hour post-quantum HMAC-SHA512 stream tokens for remote playback
 * receivers (Google Chromecast and Apple AirPlay) that cannot send
 * {@code HttpOnly} cookies to the CDN Worker.
 *
 * <p>A token is granted only for video and audio, and only in the cases of
 * {@link org.earnlumens.mediastore.application.media.RemotePlaybackRule}.
 * The client renews it by calling this endpoint again, which evaluates the
 * request from scratch.
 *
 * <p>{@code mediastore.sec.streamTokenIssuanceEnabled=false} switches issuance
 * off: the endpoint answers 503 and Chromecast and AirPlay stop, while web
 * playback is not affected.
 */
@RestController
@RequestMapping("/api/media")
public class MediaStreamTokenController {

    private static final Logger logger = LoggerFactory.getLogger(MediaStreamTokenController.class);
    private static final Pattern OBJECT_ID_HEX = Pattern.compile("^[a-f0-9]{24}$");
    private static final String PRIVATE_NO_STORE = "private, no-store";
    /** The viewer may open the entry on the web, but it cannot be sent to a receiver. */
    static final String REASON_REMOTE_UNAVAILABLE = "REMOTE_PLAYBACK_UNAVAILABLE";
    static final String REASON_ISSUANCE_DISABLED = "REMOTE_PLAYBACK_DISABLED";

    private final TenantResolver tenantResolver;
    private final MediaEntitlementService mediaEntitlementService;
    private final StreamTokenService streamTokenService;
    private final boolean issuanceEnabled;

    public MediaStreamTokenController(
            TenantResolver tenantResolver,
            MediaEntitlementService mediaEntitlementService,
            StreamTokenService streamTokenService,
            @Value("${mediastore.sec.streamTokenIssuanceEnabled:true}") boolean issuanceEnabled
    ) {
        this.tenantResolver = tenantResolver;
        this.mediaEntitlementService = mediaEntitlementService;
        this.streamTokenService = streamTokenService;
        this.issuanceEnabled = issuanceEnabled;
        if (!issuanceEnabled) {
            logger.warn("Remote-playback token issuance is switched off "
                    + "(mediastore.sec.streamTokenIssuanceEnabled=false)");
        }
    }

    @PostMapping("/stream-tokens/{entryId}")
    public ResponseEntity<?> createStreamToken(
            @PathVariable("entryId") String entryId,
            HttpServletRequest request
    ) {
        if (!issuanceEnabled) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                    .body(Map.of(
                            "error", "Remote playback unavailable",
                            "reason", REASON_ISSUANCE_DISABLED
                    ));
        }

        if (entryId == null || !OBJECT_ID_HEX.matcher(entryId).matches()) {
            return ResponseEntity.badRequest()
                    .header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                    .body(Map.of("error", "Invalid entryId"));
        }

        String tenantId = tenantResolver.resolve(request);
        if (tenantId == null || tenantId.isBlank()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                    .body(Map.of("error", "Forbidden", "reason", AccessDecision.DENIED_HIDDEN.name()));
        }

        String userId = extractUserId();
        MediaEntitlementService.RemoteCheck check =
                mediaEntitlementService.checkRemotePlayback(tenantId, userId, entryId);

        if (check.decision() == AccessDecision.DENIED_BLOCKED) {
            logger.debug("Stream token denied (DENIED_BLOCKED): tenantId={}, userId={}, entryId={}",
                    tenantId, userId, entryId);
            return ResponseEntity.status(HttpStatus.UNAVAILABLE_FOR_LEGAL_REASONS)
                    .header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                    .body(Map.of(
                            "error", "Blocked",
                            "reason", AccessDecision.DENIED_BLOCKED.name()
                    ));
        }

        if (!check.decision().allowed()) {
            logger.debug("Stream token denied ({}): tenantId={}, userId={}, entryId={}",
                    check.decision(), tenantId, userId, entryId);
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                    .body(Map.of(
                            "error", "Forbidden",
                            "reason", check.decision().name()
                    ));
        }

        if (!check.granted()) {
            return remotePlaybackUnavailable();
        }

        MediaEntitlementResponse entitlement = check.response().get();
        boolean hasR2Key = entitlement.r2Key() != null && !entitlement.r2Key().isBlank();
        boolean hasHlsPrefix = entitlement.hlsR2Prefix() != null && !entitlement.hlsR2Prefix().isBlank();
        if (!hasR2Key && !hasHlsPrefix) {
            return ResponseEntity.badRequest()
                    .header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                    .body(Map.of("error", "Entry has no streamable media"));
        }
        // The worker serves video and audio only; never sign anything else.
        if (!isPlayable(entitlement.contentType())) {
            logger.warn("Stream token refused, asset is not video or audio: tenantId={}, entryId={}, contentType={}",
                    tenantId, entryId, entitlement.contentType());
            return remotePlaybackUnavailable();
        }

        StreamTokenResponse tokenResponse = streamTokenService.issueToken(
                tenantId,
                request.getServerName(),
                entryId,
                hasR2Key ? entitlement.r2Key() : null,
                hasHlsPrefix ? entitlement.hlsR2Prefix() : null,
                entitlement.contentType(),
                check.basis().get()
        );

        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                .body(tokenResponse);
    }

    private static ResponseEntity<?> remotePlaybackUnavailable() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                .body(Map.of(
                        "error", "Forbidden",
                        "reason", REASON_REMOTE_UNAVAILABLE
                ));
    }

    private static boolean isPlayable(String contentType) {
        if (contentType == null) {
            return false;
        }
        String type = contentType.trim().toLowerCase(Locale.ROOT);
        return type.startsWith("video/") || type.startsWith("audio/");
    }

    private String extractUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof OAuth2User principal) {
            Object idAttr = principal.getAttribute("id");
            if (idAttr != null) {
                return idAttr.toString();
            }
        }
        return null;
    }
}
