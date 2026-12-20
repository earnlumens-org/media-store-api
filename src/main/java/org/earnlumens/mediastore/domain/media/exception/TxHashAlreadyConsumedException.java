package org.earnlumens.mediastore.domain.media.exception;

/**
 * The order could not be completed because another COMPLETED order already
 * holds its Stellar transaction hash. Raised by the database itself (unique
 * partial index), inside the same write that would have completed the order:
 * the order keeps the status it had.
 */
public class TxHashAlreadyConsumedException extends RuntimeException {

    public TxHashAlreadyConsumedException(String collection, String orderId, Throwable cause) {
        super("Stellar tx hash already consumed by another completed order (" + collection
                + ", orderId=" + orderId + ")", cause);
    }
}
