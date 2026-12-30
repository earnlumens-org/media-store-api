package org.earnlumens.mediastore.domain.media.repository;

import org.earnlumens.mediastore.domain.media.model.Order;
import org.earnlumens.mediastore.domain.media.model.OrderStatus;
import org.earnlumens.mediastore.domain.media.model.TargetType;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface OrderRepository {

    /**
     * Existing orders of a buyer for one entry, restricted to {@code targetType}
     * (duplicate purchase check). The filter matters: {@code TIP} orders carry
     * the tipped entry's id as context and must never be mistaken for purchases.
     */
    List<Order> findAllByTenantIdAndUserIdAndTargetTypeAndEntryId(
            String tenantId, String userId, TargetType targetType, String entryId);

    /** Existing orders of a buyer for one collection, restricted to {@code targetType} (duplicate purchase check). */
    List<Order> findAllByTenantIdAndUserIdAndTargetTypeAndCollectionId(
            String tenantId, String userId, TargetType targetType, String collectionId);

    Optional<Order> findByTenantIdAndId(String tenantId, String id);

    /** Find expired PENDING orders for cleanup within a tenant */
    List<Order> findByTenantIdAndStatusAndExpiresAtBefore(String tenantId, OrderStatus status, LocalDateTime cutoff);

    /** Find all orders for a buyer in a given status (used to expire stale PENDING orders after sequence change) */
    List<Order> findAllByTenantIdAndUserIdAndStatus(String tenantId, String userId, OrderStatus status);

    /** Count completed sales for a seller within a tenant */
    long countByTenantIdAndSellerIdAndStatus(String tenantId, String sellerId, OrderStatus status);

    /** List completed sales for a seller within a tenant, newest first */
    List<Order> findByTenantIdAndSellerIdAndStatus(String tenantId, String sellerId, OrderStatus status);

    Order save(Order order);

    // ── Atomic state-machine operations (race-condition safe) ──

    /**
     * Atomically locks an order for submission: PENDING → PROCESSING.
     * The compare-and-swap query enforces, in a single atomic operation:
     * tenant match, ownership, PENDING status and non-expired window.
     * Stores the signed XDR as part of the same update.
     *
     * @return the locked order, or empty if any precondition failed (lock not acquired)
     */
    Optional<Order> tryLockForProcessing(String tenantId, String orderId, String userId,
                                         String signedXdr, LocalDateTime now);

    /**
     * Atomically completes an order: PROCESSING → COMPLETED, setting the
     * verified Stellar tx hash and completion timestamp.
     *
     * <p>Same guarantees and exceptions as {@link #tryCompleteFrom}.
     *
     * @return the completed order, or empty if the order was no longer PROCESSING
     */
    Optional<Order> tryComplete(String tenantId, String orderId, String stellarTxHash,
                                LocalDateTime completedAt);

    /**
     * Atomically completes an order from an arbitrary expected status
     * (PROCESSING, FAILED or EXPIRED) — used by payment reconciliation when an
     * order's tx is found confirmed on-chain after a crash, a premature failure
     * or an expiry decided without a verdict of the chain.
     *
     * <p>The write that completes the order is also the one that enforces
     * that a Stellar tx hash backs at most one COMPLETED order: the database
     * rejects it when another COMPLETED order holds the hash. The hash is
     * stored in its canonical (lowercase) form.
     *
     * @return the completed order, or empty if the current status did not match {@code expected}
     * @throws org.earnlumens.mediastore.domain.media.exception.TxHashAlreadyConsumedException
     *         another COMPLETED order holds the hash; this order keeps its status
     * @throws org.earnlumens.mediastore.domain.media.exception.OrderClosingUnavailableException
     *         the uniqueness guarantee is not in place; nothing was written
     */
    Optional<Order> tryCompleteFrom(String tenantId, String orderId, OrderStatus expected,
                                    String stellarTxHash, LocalDateTime completedAt);

    /**
     * Atomic compare-and-swap of the order status.
     *
     * @return the updated order, or empty if the current status did not match {@code expected}
     */
    Optional<Order> tryTransitionStatus(String tenantId, String orderId,
                                        OrderStatus expected, OrderStatus next);

    /**
     * Anti-replay: true if any other order is already COMPLETED with this Stellar tx hash.
     * Cross-tenant on purpose — an on-chain tx hash can only ever unlock content once.
     */
    boolean existsCompletedByStellarTxHashExcludingOrder(String stellarTxHash, String excludeOrderId);

    /**
     * Atomically expires every PENDING order of a buyer except the given one
     * (single bulk update — no read-modify-write races).
     *
     * @return number of orders expired
     */
    long expirePendingOrdersForUserExcept(String tenantId, String userId, String excludeOrderId);

    // ── Payment reconciliation watchdog scans (deliberately cross-tenant) ──

    /**
     * Submitted orders in one status whose payment the chain has not settled yet
     * and whose next check is due: every FAILED one, or the PROCESSING ones that
     * no submission is working on (released to reconciliation, or with their tx
     * window closed before {@code windowClosedBefore}). Never checked first,
     * then the longest due. One status per scan, so that a pile of refused
     * submissions cannot delay the payments that were really sent.
     */
    List<Order> findAwaitingChainVerdict(OrderStatus status, LocalDateTime now, LocalDateTime windowClosedBefore,
                                         int limit);

    /**
     * Earlier payments of one buyer and kind that matter before charging them
     * again: the ones still payable (PENDING); the submitted ones that are not
     * settled for good (PROCESSING, FAILED, or EXPIRED with a check pending); and
     * the COMPLETED ones that were not delivered yet or, if completed after
     * {@code completedSince}, that the buyer is not known to have learnt about.
     */
    List<Order> findOpenAttemptsOfBuyer(String tenantId, String userId, TargetType targetType,
                                        LocalDateTime completedSince);

    /**
     * EXPIRED orders that had reached submission and are due for a check: the
     * ones closed on an absence that is not final yet and, if
     * {@code includeWithoutVerdict}, the ones an earlier version closed without
     * any verdict of the chain.
     */
    List<Order> findExpiredToCheckAgain(LocalDateTime now, boolean includeWithoutVerdict, int limit);

    /** Records whether the buyer knows that this payment went through. */
    void setBuyerInformed(String tenantId, String orderId, boolean informed);

    /** Records that the buyer has what this order paid for. */
    void markDelivered(String tenantId, String orderId, LocalDateTime deliveredAt);

    /** COMPLETED orders not marked as delivered, newest first. */
    List<Order> findPaidAndNotDelivered(int limit);

    /** Same, for a buyer who has just read the outcome; does nothing if they had tried to pay again meanwhile. */
    void buyerSawOutcome(String tenantId, String orderId);

    /** Schedules the next check of an order. Does not touch its status. */
    void scheduleReconciliation(String tenantId, String orderId, LocalDateTime nextReconcileAt);

    /**
     * Atomically closes an order as unpaid on a verdict of the chain:
     * {@code expected} → EXPIRED.
     *
     * @param verdictAt   when the chain first proved it
     * @param nextCheckAt when to check it again, or null if the closing is final
     * @return the closed order, or empty if the current status did not match {@code expected}
     */
    Optional<Order> tryCloseUnpaid(String tenantId, String orderId, OrderStatus expected,
                                   LocalDateTime verdictAt, LocalDateTime nextCheckAt);

    /**
     * Orders in {@code status} completed strictly after {@code cutoff},
     * <b>oldest first</b>, at most {@code limit} — the page of the
     * entitlement backfill cursor (H5).
     */
    List<Order> findByStatusAndCompletedAtAfter(OrderStatus status, LocalDateTime cutoff, int limit);
}
