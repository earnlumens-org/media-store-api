package org.earnlumens.mediastore.application.media;

import org.earnlumens.mediastore.domain.media.model.Entry;
import org.earnlumens.mediastore.domain.media.model.EntryStatus;
import org.earnlumens.mediastore.domain.media.model.EntryType;

import java.util.Optional;

/**
 * Which viewers may send an entry to a remote receiver (Chromecast, AirPlay).
 * It is narrower than {@link ContentAccessPolicy}: a remote-playback token is
 * a bearer credential that leaves the session, so it is granted only for
 * video and audio, and only in two cases.
 * <ol>
 *   <li>The entry is published ({@code PUBLISHED} or {@code UNLISTED}) and the
 *       viewer may open it: it is free, or they hold an entitlement, or they
 *       are its author.</li>
 *   <li>The viewer bought the entry and its author archived it afterwards:
 *       {@code ARCHIVED}, archived from a published status, with a valid
 *       entitlement and no moderation block.</li>
 * </ol>
 * Everything else is refused, the author included: drafts, entries in review,
 * approved but never published, rejected, suspended or deleted. Web playback
 * is not affected by this rule.
 */
public final class RemotePlaybackRule {

    private RemotePlaybackRule() {
    }

    /**
     * @param result the outcome of {@link ContentAccessPolicy#evaluate} for this entry and viewer
     * @return the basis on which a token may be granted, or empty when it may not
     */
    public static Optional<StreamAccessBasis> basisFor(Entry entry, ContentAccessPolicy.Result result) {
        if (entry.isBlocked() || !result.allowed()) {
            return Optional.empty();
        }
        if (entry.getType() != EntryType.VIDEO && entry.getType() != EntryType.AUDIO) {
            return Optional.empty();
        }

        if (ContentAccessPolicy.isPubliclyVisible(entry.getStatus())) {
            if (result.owner()) {
                return Optional.of(StreamAccessBasis.OWNER);
            }
            return Optional.of(result.entitled() ? StreamAccessBasis.ENTITLEMENT : StreamAccessBasis.PUBLIC);
        }

        // previousStatus is the status the author archived the entry from. An
        // entry archived while in review, rejected, suspended or still a draft
        // was not withdrawn by a plain archive of published content.
        boolean archivedWhilePublished = entry.getStatus() == EntryStatus.ARCHIVED
                && ContentAccessPolicy.isPubliclyVisible(entry.getPreviousStatus());
        if (archivedWhilePublished && result.entitled()) {
            return Optional.of(StreamAccessBasis.ARCHIVED_PURCHASE);
        }
        return Optional.empty();
    }
}
