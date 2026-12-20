package org.earnlumens.mediastore.infrastructure.persistence.payment;

import com.mongodb.client.model.IndexOptions;
import org.bson.Document;

import java.util.List;
import java.util.Locale;

/**
 * Definition of the unique partial index that lets a Stellar transaction hash
 * back at most one COMPLETED order (EL-PAY-001), in {@code orders} and in
 * {@code plan_orders}.
 *
 * <p>Partial on purpose: only COMPLETED orders whose hash is a string are
 * constrained, so the write that completes an order is the same write that
 * checks uniqueness. The pre-existing non-unique index on
 * {@code stellarTxHash} stays: it serves lookups in any status.
 *
 * <p>Scope is global, not per tenant: a Stellar hash is unique on the network.
 */
public final class CompletedTxHashIndex {

    public static final String ORDERS = "orders";
    public static final String PLAN_ORDERS = "plan_orders";

    public static final String ORDERS_INDEX = "uq_order_completed_stellar_tx";
    public static final String PLAN_ORDERS_INDEX = "uq_plan_order_completed_stellar_tx";

    private static final String COMPLETED = "COMPLETED";

    private CompletedTxHashIndex() {
    }

    public static List<String> collections() {
        return List.of(ORDERS, PLAN_ORDERS);
    }

    public static String nameFor(String collection) {
        return switch (collection) {
            case ORDERS -> ORDERS_INDEX;
            case PLAN_ORDERS -> PLAN_ORDERS_INDEX;
            default -> throw new IllegalArgumentException("No completed-tx-hash index for " + collection);
        };
    }

    public static Document keys() {
        return new Document("stellarTxHash", 1);
    }

    public static Document partialFilter() {
        return new Document("status", COMPLETED)
                .append("stellarTxHash", new Document("$type", "string"));
    }

    public static IndexOptions options(String collection) {
        return new IndexOptions()
                .name(nameFor(collection))
                .unique(true)
                .partialFilterExpression(partialFilter());
    }

    /** Whether an index document returned by the server is exactly this index. */
    public static boolean matches(String collection, Document index) {
        return nameFor(collection).equals(index.getString("name"))
                && Boolean.TRUE.equals(index.get("unique"))
                && keys().equals(index.get("key"))
                && partialFilter().equals(index.get("partialFilterExpression"));
    }

    /**
     * Canonical form of a Stellar transaction hash: lowercase hex. The index
     * compares bytes, so the hash is normalized in the write it constrains.
     */
    public static String canonical(String txHash) {
        return txHash == null ? null : txHash.trim().toLowerCase(Locale.ROOT);
    }
}
