package org.earnlumens.mediastore.application.payment;

import org.earnlumens.mediastore.application.payment.PaymentService.ReconcileOutcome;
import org.earnlumens.mediastore.application.plan.PlanOrderService;
import org.earnlumens.mediastore.domain.media.model.Order;
import org.earnlumens.mediastore.domain.media.model.OrderStatus;
import org.earnlumens.mediastore.domain.media.model.TargetType;
import org.earnlumens.mediastore.domain.media.repository.EntitlementRepository;
import org.earnlumens.mediastore.domain.media.repository.OrderRepository;
import org.earnlumens.mediastore.infrastructure.lock.DistributedLockService;
import org.earnlumens.mediastore.infrastructure.persistence.plan.PlanOrderDocument;
import org.earnlumens.mediastore.infrastructure.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * Periodic reconciliation watchdog enforcing the core payment invariant:
 * <b>a payment confirmed on-chain ALWAYS ends with the content released</b>
 * (COMPLETED order + ACTIVE entitlement), no matter where the server crashed
 * or which network call failed during {@code submit()}.
 *
 * <p>Repairs, all against Horizon as the only source of truth:
 * <ol>
 *   <li><b>Payments without a verdict</b> — every order (content, tips,
 *       publishing and plan) that reached submission and is neither completed
 *       nor proven unpaid: PROCESSING after a crash or an unconfirmed
 *       submission, and FAILED, whose tx may have landed anyway. Confirmed
 *       on-chain → complete + entitle; proven unpaid → EXPIRED so the buyer can
 *       retry; <b>anything else → left as it is and checked again</b>, less often
 *       as it ages, for as long as it takes (PCI-01). An order still unsettled
 *       {@link #ALERT_AFTER} after its window is reported with the marker
 *       {@value #UNSETTLED_MARKER}.</li>
 *   <li><b>EXPIRED, but not for good</b> — orders closed because their tx was
 *       absent, checked again before that is final
 *       ({@link PaymentService#nextAbsenceCheck}); and orders closed by an
 *       earlier version, which could not tell "not paid" from "could not
 *       read", examined until the chain settles them.</li>
 *   <li><b>COMPLETED without what was bought</b> — server died (or Mongo failed)
 *       between completion and delivery. Recreates the missing entitlement
 *       through the idempotent upsert (S-06), or applies the effect of the
 *       publishing payment that is not marked as delivered. <b>No time window</b>
 *       (H5): every cycle pages through COMPLETED orders oldest-first with a
 *       {@code completedAt} cursor; when the end is reached the cursor wraps,
 *       so the whole history is re-verified continuously and from the first
 *       cycle after a restart. Each repair is logged at ERROR with the marker
 *       {@value #ALERT_MARKER} (alert), together with the age of the oldest
 *       unrepaired order seen (lag).</li>
 * </ol>
 *
 * <p>All state transitions inside {@link PaymentService#reconcileOrder(Order)}
 * are CAS operations, so this watchdog is safe to run on multiple instances
 * (the distributed lock merely avoids redundant Horizon traffic) and can never
 * race a live submit into a double entitlement or a downgraded COMPLETED order.
 */
@Component
public class PaymentReconciliationWatchdog {

    private static final Logger logger = LoggerFactory.getLogger(PaymentReconciliationWatchdog.class);

    /** Max orders examined per scan per cycle (keeps Horizon traffic bounded). */
    private static final int BATCH_SIZE = 50;

    /**
     * Same, for the re-examination of EXPIRED orders: it is not urgent, each
     * one costs several requests, and public Horizon nodes meter them by the hour.
     */
    static final int EXPIRED_BATCH_SIZE = 10;

    /** Page size of the entitlement backfill (no Horizon traffic: Mongo only). */
    static final int BACKFILL_PAGE_SIZE = BATCH_SIZE * 10;

    /** Stable log marker for alerting on repaired entitlements (H5 criterion 3). */
    public static final String ALERT_MARKER = "ENTITLEMENT_BACKFILL_REPAIRED";

    /** Cursor start: before any order ever completed. */
    private static final LocalDateTime EPOCH = LocalDateTime.of(1970, 1, 1, 0, 0);

    /** Stable log marker for alerting: a submitted payment the chain has not settled long after its window. */
    public static final String UNSETTLED_MARKER = "PAYMENT_UNSETTLED";

    static final Duration ALERT_AFTER = Duration.ofMinutes(15);

    /** Pause between scans of EXPIRED orders once none is due. */
    static final Duration EXPIRED_SCAN_PAUSE = Duration.ofMinutes(10);

    private final OrderRepository orderRepository;
    private final EntitlementRepository entitlementRepository;
    private final PaymentService paymentService;
    private final PlanOrderService planOrderService;
    private final DistributedLockService lockService;
    private final boolean reexamineExpired;

    /** In memory on purpose: a restart scans again at once. */
    private volatile LocalDateTime nextExpiredScanAt = EPOCH;

    /**
     * Backfill cursor: {@code completedAt} of the last order examined. In
     * memory on purpose — a restart simply restarts the scan from the oldest
     * order, which is the desired "run on startup" behaviour.
     */
    private volatile LocalDateTime backfillCursor = EPOCH;

    public PaymentReconciliationWatchdog(OrderRepository orderRepository,
                                         EntitlementRepository entitlementRepository,
                                         PaymentService paymentService,
                                         PlanOrderService planOrderService,
                                         DistributedLockService lockService,
                                         @Value("${mediastore.payments.reexamine-expired:true}")
                                         boolean reexamineExpired,
                                         @Value("${mediastore.payments.reconcile-completed-lookback-hours:24}")
                                         long completedLookbackHours) {
        this.orderRepository = orderRepository;
        this.entitlementRepository = entitlementRepository;
        this.paymentService = paymentService;
        this.planOrderService = planOrderService;
        this.reexamineExpired = reexamineExpired;
        this.lockService = lockService;
        // Retained for configuration compatibility; the backfill no longer has a window (H5).
    }

    @Scheduled(fixedDelayString = "${mediastore.payments.watchdog-interval-ms:30000}",
               initialDelayString = "${mediastore.payments.watchdog-interval-ms:30000}")
    public void run() {
        if (!lockService.tryAcquire("payment-reconciliation-watchdog", Duration.ofSeconds(25))) {
            return; // another instance is running this cycle
        }
        runCycle();
    }

    /**
     * The cycle itself. Safe to run at the same time in several instances: the
     * lease only spares Horizon the repeated reads.
     */
    public void runCycle() {
        TenantContext.runWithoutTenant(() -> {
            // Mongo only and first, so a Horizon outage cannot hold it back. Each
            // part on its own: none of them failing may stop the others.
            int recovered = quietly("delivery", this::deliverWhatWasPaid)
                    + quietly("entitlement repair", this::repairMissingEntitlements)
                    + quietly("reconciliation", this::reconcileUnsettled);
            if (recovered > 0) {
                logger.info("Payment reconciliation cycle complete: repaired {} order(s)", recovered);
            }
        });
    }

    private static int quietly(String step, IntSupplier work) {
        try {
            return work.getAsInt();
        } catch (Exception e) {
            logger.error("Payment reconciliation cycle: {} failed: {}", step, e.getMessage(), e);
            return 0;
        }
    }

    /** An order of either collection, with what the cycle needs to do with it. */
    private record Unsettled(String kind, String id, String status, String txHash, LocalDateTime expiresAt,
                             LocalDateTime alertFrom, Supplier<ReconcileOutcome> reconcile,
                             Consumer<LocalDateTime> scheduleNext) {}

    /**
     * One pass over the orders due for a check. Stops at the first one no
     * Horizon node could answer for: the rest would only wait for the same
     * timeouts, and nothing is lost by checking them in the next cycle.
     */
    private int reconcileUnsettled() {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        LocalDateTime windowClosedBefore = now.minusSeconds(PaymentService.RECONCILE_GRACE_SECONDS);

        List<Unsettled> due = new ArrayList<>();
        for (OrderStatus status : List.of(OrderStatus.PROCESSING, OrderStatus.FAILED)) {
            orderRepository.findAwaitingChainVerdict(status, now, windowClosedBefore, BATCH_SIZE)
                    .forEach(o -> due.add(unsettled(o)));
        }
        planOrderService.findAwaitingChainVerdict(now, windowClosedBefore, BATCH_SIZE)
                .forEach(o -> due.add(unsettled(o)));
        if (!now.isBefore(nextExpiredScanAt)) {
            int open = due.size();
            orderRepository.findExpiredToCheckAgain(now, reexamineExpired, EXPIRED_BATCH_SIZE)
                    .forEach(o -> due.add(unsettled(o)));
            planOrderService.findExpiredToCheckAgain(now, reexamineExpired, EXPIRED_BATCH_SIZE)
                    .forEach(o -> due.add(unsettled(o)));
            if (due.size() == open) {
                nextExpiredScanAt = now.plus(EXPIRED_SCAN_PAUSE);
            }
        }

        int recovered = 0;
        for (Unsettled order : due) {
            ReconcileOutcome outcome = reconcileQuietly(order);
            if (outcome == ReconcileOutcome.COMPLETED) {
                recovered++;
            } else if (outcome == null || !outcome.isClosedAsUnpaid()) {
                keepWatching(order, outcome);
            }
            if (outcome == ReconcileOutcome.UNREADABLE) {
                logger.warn("Payment reconciliation: Horizon unreadable, {} due order(s) left for the next cycle",
                        due.size() - due.indexOf(order) - 1);
                break;
            }
        }
        return recovered;
    }

    private Unsettled unsettled(Order o) {
        return new Unsettled("order", o.getId(), String.valueOf(o.getStatus()), o.getStellarTxHash(), o.getExpiresAt(),
                alertFrom(o.getExpiresAt(), o.getChainVerdictAt()), () -> paymentService.reconcileOrder(o),
                next -> orderRepository.scheduleReconciliation(o.getTenantId(), o.getId(), next));
    }

    private Unsettled unsettled(PlanOrderDocument o) {
        return new Unsettled("planOrder", o.getId(), o.getStatus(), o.getStellarTxHash(), o.getExpiresAt(),
                alertFrom(o.getExpiresAt(), o.getChainVerdictAt()), () -> planOrderService.reconcile(o),
                next -> planOrderService.scheduleReconciliation(o.getId(), next));
    }

    /** @return the outcome, or null if the attempt itself failed */
    private ReconcileOutcome reconcileQuietly(Unsettled order) {
        try {
            return order.reconcile().get();
        } catch (Exception e) {
            logger.error("Failed to reconcile {} {} (status={}): {}",
                    order.kind(), order.id(), order.status(), e.getMessage(), e);
            return null;
        }
    }

    /** Schedules the next check, so that no order holds back the others, and reports the ones taking too long. */
    private void keepWatching(Unsettled order, ReconcileOutcome outcome) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        try {
            order.scheduleNext().accept(now.plus(nextCheckDelay(order.expiresAt(), now)));
        } catch (Exception e) {
            logger.error("Could not schedule the next check of {} {}: {}", order.kind(), order.id(), e.getMessage());
        }
        if (order.alertFrom().isBefore(now)) {
            logger.error("{} kind={} orderId={} status={} txHash={} expiresAt={} lastOutcome={}", UNSETTLED_MARKER,
                    order.kind(), order.id(), order.status(), order.txHash(), order.expiresAt(), outcome);
        }
    }

    /**
     * From when an order still being checked is reported: {@link #ALERT_AFTER}
     * its window or, once closed on a proof, {@link #ALERT_AFTER} the last look
     * that should have made the closing final.
     */
    static LocalDateTime alertFrom(LocalDateTime expiresAt, LocalDateTime chainVerdictAt) {
        LocalDateTime settledBy = chainVerdictAt != null
                ? chainVerdictAt.plus(PaymentService.LAST_ABSENCE_CHECK) : expiresAt;
        return settledBy == null ? EPOCH : settledBy.plus(ALERT_AFTER);
    }

    /** Every cycle while the payment is recent, then progressively less often; never stops. */
    static Duration nextCheckDelay(LocalDateTime expiresAt, LocalDateTime now) {
        if (expiresAt == null) {
            return Duration.ofHours(1);
        }
        Duration age = Duration.between(expiresAt, now);
        if (age.compareTo(Duration.ofMinutes(15)) < 0) {
            return Duration.ZERO;
        }
        if (age.compareTo(Duration.ofHours(1)) < 0) {
            return Duration.ofMinutes(2);
        }
        return age.compareTo(Duration.ofDays(1)) < 0 ? Duration.ofMinutes(10) : Duration.ofHours(1);
    }

    /**
     * What is paid and not marked as delivered: the process stopped, or the store
     * failed, right after the payment was confirmed. Asked for directly, so it does
     * not depend on the scan of the whole history getting there.
     */
    private int deliverWhatWasPaid() {
        return deliverMissing(orderRepository.findPaidAndNotDelivered(BACKFILL_PAGE_SIZE));
    }

    /**
     * One page of the window-less entitlement backfill (H5): COMPLETED orders
     * after the cursor, oldest first. Idempotent (the upsert of S-06) and safe
     * with several instances (each repair is a conditional write guarded by
     * the H9 unique indexes). Runs on demand too — see {@link #backfillMissingEntitlements()}.
     */
    private int repairMissingEntitlements() {
        return backfillPage();
    }

    /**
     * Runs the backfill over the <b>entire</b> history right now (operator /
     * startup use), page after page until the scan wraps.
     *
     * @return entitlements repaired
     */
    public int backfillMissingEntitlements() {
        backfillCursor = EPOCH;
        int repaired = 0;
        do {
            repaired += backfillPage();
        } while (!backfillCursor.equals(EPOCH));
        return repaired;
    }

    private int backfillPage() {
        LocalDateTime after = backfillCursor;
        List<Order> completed = orderRepository.findByStatusAndCompletedAtAfter(
                OrderStatus.COMPLETED, after, BACKFILL_PAGE_SIZE);
        if (completed.isEmpty()) {
            backfillCursor = EPOCH;
            return 0;
        }
        // Advance (or wrap when the history is exhausted) before repairing so a
        // throwing page never stalls the cursor. A page that cannot advance
        // (all orders share one completedAt) wraps as well rather than loop.
        LocalDateTime last = completed.get(completed.size() - 1).getCompletedAt();
        boolean exhausted = completed.size() < BACKFILL_PAGE_SIZE || last == null || !last.minus(Duration.ofMillis(1)).isAfter(after);
        // One millisecond (the precision of the store) back: the orders completed in
        // the same one as the last of this page may not have fitted in it.
        backfillCursor = exhausted ? EPOCH : last.minus(Duration.ofMillis(1));

        // Tips and publishing payments never have an entitlement to look for.
        return deliverMissing(completed.stream().filter(order -> switch (order.getTargetType()) {
            case TIP, PUBLISH_FEE, PUBLISH_FAST_PASS -> false;
            case null, default -> true;
        }).toList());
    }

    private int deliverMissing(List<Order> completed) {
        if (completed.isEmpty()) {
            return 0;
        }
        Set<String> withEntitlement = entitlementRepository.findOrderIdsWithEntitlements(
                completed.stream().map(Order::getId).toList());
        LocalDateTime justNow = LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1);
        int repaired = 0;
        LocalDateTime oldestMissing = null;
        for (Order order : completed) {
            try {
                if (withEntitlement.contains(order.getId())) {
                    if (order.getDeliveredAt() == null) { // paid before there was a mark
                        orderRepository.markDelivered(
                                order.getTenantId(), order.getId(), LocalDateTime.now(ZoneOffset.UTC));
                    }
                    continue;
                }
                if (!paymentService.ensureEntitlement(order)) {
                    continue; // nothing was missing: only the mark, or the right came from another payment
                }
                if (order.getCompletedAt() != null && order.getCompletedAt().isAfter(justNow)) {
                    continue; // whoever confirmed it was about to deliver it: nothing to report
                }
                repaired++;
                if (oldestMissing == null) {
                    oldestMissing = order.getCompletedAt();
                }
                logger.error("{} orderId={} userId={} targetType={} entryId={} collectionId={} completedAt={} txHash={}",
                        ALERT_MARKER, order.getId(), order.getUserId(), order.getTargetType(), order.getEntryId(),
                        order.getCollectionId(), order.getCompletedAt(), order.getStellarTxHash());
            } catch (Exception e) {
                logger.error("Failed to deliver what order {} paid for, it will be tried again: {}",
                        order.getId(), e.getMessage(), e);
            }
        }
        if (repaired > 0) {
            long lagSeconds = oldestMissing == null ? -1
                    : Duration.between(oldestMissing, LocalDateTime.now(ZoneOffset.UTC)).getSeconds();
            logger.error("{} summary repaired={} page={} oldestMissingCompletedAt={} lagSeconds={}",
                    ALERT_MARKER, repaired, completed.size(), oldestMissing, lagSeconds);
        }
        return repaired;
    }
}
