package org.earnlumens.mediastore.application.media;

import org.earnlumens.mediastore.domain.media.dto.response.MediaEntitlementResponse;
import org.earnlumens.mediastore.domain.media.model.Asset;
import org.earnlumens.mediastore.domain.media.model.AssetStatus;
import org.earnlumens.mediastore.domain.media.model.Entry;
import org.earnlumens.mediastore.domain.media.model.EntryType;
import org.earnlumens.mediastore.domain.media.model.EntryVersion;
import org.earnlumens.mediastore.domain.media.model.MediaKind;
import org.earnlumens.mediastore.domain.media.repository.AssetRepository;
import org.earnlumens.mediastore.domain.media.repository.EntryRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Optional;

@Service
public class MediaEntitlementService {

    private static final Logger logger = LoggerFactory.getLogger(MediaEntitlementService.class);

    /** Outcome of a CDN entitlement check: the decision plus, when allowed, the asset to serve and entry duration. */
    public record Check(AccessDecision decision, Optional<MediaEntitlementResponse> response, Integer durationSec) {
        public Check(AccessDecision decision, Optional<MediaEntitlementResponse> response) {
            this(decision, response, null);
        }
        static Check denied(AccessDecision decision) { return new Check(decision, Optional.empty(), null); }
    }

    /**
     * Outcome of a remote-playback check. {@code decision} is the web access
     * decision; {@code basis} is present only when a remote-playback token may
     * be granted, and then {@code response} carries the asset to sign.
     */
    public record RemoteCheck(AccessDecision decision,
                              Optional<StreamAccessBasis> basis,
                              Optional<MediaEntitlementResponse> response) {
        static RemoteCheck denied(AccessDecision decision) {
            return new RemoteCheck(decision, Optional.empty(), Optional.empty());
        }
        /** The viewer may open the entry on the web, but not send it to a receiver. */
        static RemoteCheck webOnly() {
            return new RemoteCheck(AccessDecision.ALLOWED, Optional.empty(), Optional.empty());
        }
        public boolean granted() {
            return basis.isPresent() && response.isPresent();
        }
    }

    private final EntryRepository entryRepository;
    private final AssetRepository assetRepository;
    private final ContentAccessPolicy accessPolicy;

    public MediaEntitlementService(EntryRepository entryRepository,
                                   AssetRepository assetRepository,
                                   ContentAccessPolicy accessPolicy) {
        this.entryRepository = entryRepository;
        this.assetRepository = assetRepository;
        this.accessPolicy = accessPolicy;
    }

    /**
     * Checks whether a user is entitled to access a media entry's full asset.
     * <p>
     * The decision is delegated to {@link ContentAccessPolicy} — the same
     * rule the public detail page applies (H3: the CDN is never more
     * permissive than the UI). In short: a moderation block denies everyone;
     * the owner always passes; free content is served only while publicly
     * visible (D-19); paid content needs an ACTIVE entitlement backed by a
     * COMPLETED order, in any status the creator or a review can set.
     *
     * @param tenantId the tenant identifier
     * @param userId   the requesting user's OAuth user ID (JWT subject), or {@code null} if unauthenticated
     * @param entryId  the entry identifier
     * @return the entitlement response if allowed, empty otherwise
     */
    public Optional<MediaEntitlementResponse> checkEntitlement(String tenantId, String userId, String entryId) {
        return check(tenantId, userId, entryId).response();
    }

    /** Same as {@link #checkEntitlement} but also exposes the denial reason. */
    public Check check(String tenantId, String userId, String entryId) {
        Optional<Entry> optEntry = entryRepository.findByTenantIdAndId(tenantId, entryId);
        if (optEntry.isEmpty()) {
            logger.debug("Entry not found: tenantId={}, entryId={}", tenantId, entryId);
            return Check.denied(AccessDecision.DENIED_HIDDEN);
        }

        Entry entry = optEntry.get();
        ContentAccessPolicy.Result result = accessPolicy.evaluate(tenantId, entry, userId);
        if (!result.allowed()) {
            logger.debug("Access denied ({}): tenantId={}, userId={}, entryId={}, status={}",
                    result.decision(), tenantId, userId, entryId, entry.getStatus());
            return Check.denied(result.decision());
        }

        logger.debug("Access granted ({}): userId={}, entryId={}",
                result.owner() ? "owner" : result.entitled() ? "entitlement" : "public", userId, entryId);
        // N8-lite: a buyer is served the version they acquired; owner, public
        // and free viewers read the live document (currentVersion).
        EntryVersion purchased = result.entitled()
                ? ContentVersionService.purchasedVersion(entry, result.rightStart()) : null;
        Optional<MediaEntitlementResponse> response = buildAssetResponse(tenantId, entry, purchased);
        return new Check(
                response.isPresent() ? AccessDecision.ALLOWED : AccessDecision.DENIED_HIDDEN,
                response,
                entry.getDurationSec()
        );
    }

    /**
     * Whether a remote-playback token may be issued for this viewer and entry,
     * and on which basis ({@link RemotePlaybackRule}). Evaluated on every
     * request, so a renewal is refused once its case no longer holds.
     */
    public RemoteCheck checkRemotePlayback(String tenantId, String userId, String entryId) {
        Optional<Entry> optEntry = entryRepository.findByTenantIdAndId(tenantId, entryId);
        if (optEntry.isEmpty()) {
            return RemoteCheck.denied(AccessDecision.DENIED_HIDDEN);
        }

        Entry entry = optEntry.get();
        ContentAccessPolicy.Result result = accessPolicy.evaluate(tenantId, entry, userId);
        if (!result.allowed()) {
            return RemoteCheck.denied(result.decision());
        }

        Optional<StreamAccessBasis> basis = RemotePlaybackRule.basisFor(entry, result);
        if (basis.isEmpty()) {
            logger.debug("Remote playback refused: tenantId={}, userId={}, entryId={}, type={}, status={}",
                    tenantId, userId, entryId, entry.getType(), entry.getStatus());
            return RemoteCheck.webOnly();
        }

        EntryVersion purchased = result.entitled()
                ? ContentVersionService.purchasedVersion(entry, result.rightStart()) : null;
        Optional<MediaEntitlementResponse> response = buildAssetResponse(tenantId, entry, purchased);
        if (response.isEmpty()) {
            return RemoteCheck.denied(AccessDecision.DENIED_HIDDEN);
        }
        return new RemoteCheck(AccessDecision.ALLOWED, basis, response);
    }

    private Optional<MediaEntitlementResponse> buildAssetResponse(String tenantId, Entry entry, EntryVersion purchased) {
        String entryId = entry.getId();
        // Version pointer first (D-14); the latest READY FULL is the fallback
        // for unversioned entries and for a pointer whose asset is not READY (H8).
        Optional<Asset> optAsset = Optional.empty();
        if (purchased != null && purchased.getAssetId() != null) {
            optAsset = assetRepository.findByTenantIdAndEntryId(tenantId, entryId).stream()
                    .filter(a -> purchased.getAssetId().equals(a.getId()))
                    .filter(a -> a.getKind() == MediaKind.FULL && a.getStatus() == AssetStatus.READY)
                    .findFirst();
        }
        if (optAsset.isEmpty()) {
            optAsset = assetRepository
                    .findByTenantIdAndEntryIdAndKindAndStatus(tenantId, entryId, MediaKind.FULL, AssetStatus.READY);
        }

        if (optAsset.isEmpty()) {
            // RESOURCE entries can be text-only (no file upload).
            // Grant access so the frontend can render resourceContent.
            if (entry.getType() == EntryType.RESOURCE) {
                logger.debug("Text-only RESOURCE entry, granting access: tenantId={}, entryId={}", tenantId, entryId);
                return Optional.of(new MediaEntitlementResponse(true, null, null, null, null, null));
            }
            logger.warn("No READY FULL asset found: tenantId={}, entryId={}", tenantId, entryId);
            return Optional.empty();
        }

        Asset asset = optAsset.get();

        // Resolve HLS R2 prefix: the purchased version's own prefix when the
        // buyer is pinned to it; otherwise the entry's stored prefix. There is
        // no computed fallback: the legacy "public/media/<id>/hls" layout was
        // migrated and retired (I-02(e)), so an entry flagged hlsReady without
        // a stored prefix has no HLS rendition to serve.
        String hlsPrefix = null;
        if (purchased != null && purchased.getHlsR2Prefix() != null) {
            hlsPrefix = purchased.getHlsR2Prefix();
        } else if (entry.isHlsReady()) {
            hlsPrefix = entry.getHlsR2Prefix();
            if (hlsPrefix == null) {
                logger.warn("Entry flagged hlsReady without a stored HLS prefix: tenantId={}, entryId={}", tenantId, entryId);
            }
        }

        return Optional.of(new MediaEntitlementResponse(
                true,
                asset.getR2Key(),
                asset.getContentType(),
                computeContentDisposition(asset),
                asset.getFileName(),
                hlsPrefix
        ));
    }

    private String computeContentDisposition(Asset asset) {
        String ct = asset.getContentType();
        String fn = asset.getFileName();

        boolean inline = ct != null && (
                ct.startsWith("image/") ||
                ct.startsWith("video/") ||
                ct.startsWith("audio/") ||
                "application/pdf".equals(ct)
        );

        String disposition = inline ? "inline" : "attachment";
        if (fn != null && !fn.isBlank()) {
            String safeName = fn.replace("\"", "\\\"");
            disposition += "; filename=\"" + safeName + "\"";
        }
        return disposition;
    }
}
