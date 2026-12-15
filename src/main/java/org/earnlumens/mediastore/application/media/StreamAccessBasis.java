package org.earnlumens.mediastore.application.media;

/**
 * Why a remote-playback token was granted. Recorded in the token ({@code ab})
 * so the CDN worker can tell a buyer of archived content from a viewer of
 * content that is not published.
 */
public enum StreamAccessBasis {
    /** Free entry, publicly visible. */
    PUBLIC("pub"),
    /** Active entitlement on a published entry. */
    ENTITLEMENT("ent"),
    /** Author of a published entry. */
    OWNER("own"),
    /** Purchased while published and archived afterwards by its author. */
    ARCHIVED_PURCHASE("arc");

    private final String claim;

    StreamAccessBasis(String claim) {
        this.claim = claim;
    }

    public String claim() {
        return claim;
    }
}
