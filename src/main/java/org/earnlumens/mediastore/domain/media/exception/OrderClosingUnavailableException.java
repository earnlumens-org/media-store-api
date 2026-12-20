package org.earnlumens.mediastore.domain.media.exception;

/**
 * Orders cannot be completed right now because the unique index that makes a
 * Stellar transaction hash usable at most once is missing, or its presence
 * could not be verified. Closing without it would be closing without the
 * guarantee, so the order is left as it is for reconciliation to retry.
 */
public class OrderClosingUnavailableException extends RuntimeException {

    public OrderClosingUnavailableException(String collection, String reason) {
        super("Refusing to complete orders in " + collection + ": " + reason);
    }
}
