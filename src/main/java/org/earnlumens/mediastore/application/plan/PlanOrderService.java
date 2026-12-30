package org.earnlumens.mediastore.application.plan;

import org.earnlumens.mediastore.application.payment.PaymentService;
import org.earnlumens.mediastore.application.payment.PaymentService.ReconcileOutcome;
import org.earnlumens.mediastore.application.payment.StellarTransactionService;
import org.earnlumens.mediastore.application.payment.StellarTransactionService.ChainVerdict;
import org.earnlumens.mediastore.domain.media.exception.OrderClosingUnavailableException;
import org.earnlumens.mediastore.domain.media.exception.TxHashAlreadyConsumedException;
import org.earnlumens.mediastore.domain.media.model.Order;
import org.earnlumens.mediastore.domain.media.model.OrderStatus;
import org.earnlumens.mediastore.domain.media.model.PaymentSplit;
import org.earnlumens.mediastore.domain.media.model.SplitRole;
import org.earnlumens.mediastore.infrastructure.billing.read.PlatformBillingConfigReadModel;
import org.earnlumens.mediastore.infrastructure.billing.read.PlatformBillingConfigReadRepository;
import org.earnlumens.mediastore.infrastructure.config.PlatformConfig;
import org.earnlumens.mediastore.infrastructure.config.StellarConfig;
import org.earnlumens.mediastore.infrastructure.external.admin.PlanApplyClient;
import org.earnlumens.mediastore.infrastructure.external.pricing.XlmUsdPriceService;
import org.earnlumens.mediastore.infrastructure.persistence.payment.CompletedOrderClosing;
import org.earnlumens.mediastore.infrastructure.persistence.payment.CompletedTxHashIndex;
import org.earnlumens.mediastore.infrastructure.persistence.plan.PlanOrderDocument;
import org.earnlumens.mediastore.infrastructure.persistence.plan.PlanOrderMongoRepository;
import org.earnlumens.mediastore.infrastructure.tenant.read.TenantConfigService;
import org.earnlumens.mediastore.infrastructure.tenant.read.TenantReadModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Two-phase Stellar purchase of the Pro plan (custom-domain-upgrade 1B).
 *
 * <p>Reuses the audited payment pipeline of {@link StellarTransactionService}
 * (build unsigned XDR → user signs → strict verification → Horizon submission
 * → mandatory on-chain confirmation) with plan-specific rules:
 * <ul>
 *   <li>Only the tenant OWNER can buy ({@code ownerOauthUserId} verified
 *       against the tenants read model, never from the client).</li>
 *   <li>Price comes from the global {@code platform_billing_config}
 *       (SUPERADMIN-controlled), converted USD→XLM at the locked snapshot
 *       rate. 100% goes to the platform wallet.</li>
 *   <li>Orders live in {@code plan_orders}; admin-api applies the plan
 *       (callback + backup sweep) because it is the only writer of
 *       {@code tenants}.</li>
 *   <li>Renewal is the same purchase — admin-api extends from
 *       {@code max(now, planExpiresAt)}.</li>
 * </ul>
 */
@Service
public class PlanOrderService {

    private static final Logger logger = LoggerFactory.getLogger(PlanOrderService.class);

    private static final BigDecimal ONE_HUNDRED = new BigDecimal("100.00");
    private static final Pattern STELLAR_PUBLIC_KEY = Pattern.compile("^G[A-Z2-7]{55}$");
    private static final FindAndModifyOptions RETURN_NEW = FindAndModifyOptions.options().returnNew(true);

    /** On-chain confirmation polling (mirrors PaymentService). */
    private static final int ONCHAIN_VERIFY_MAX_ATTEMPTS = 10;
    private static final int ONCHAIN_VERIFY_CONFIRMED_ATTEMPTS = 4;
    private static final long ONCHAIN_VERIFY_DELAY_MS = 2_000L;

    /**
     * How long a completed payment keeps a new one from being prepared. Renewals
     * are legitimate, but right after a completion the owner may still believe
     * that it failed: the answer to their submit can be lost or inconclusive
     * while the payment completes behind it.
     */
    private static final long JUST_PAID_MINUTES = 15L;

    /**
     * How far back a payment that was answered as completed is told again before
     * charging: that answer may not have arrived. The panel stops waiting before a
     * slow confirmation ends, and shows it as failed.
     */
    private static final long UNSEEN_COMPLETION_HOURS = 24L;

    public enum PlanPeriod { MONTHLY, YEARLY }

    public record PreparePlanResponse(String orderId, String unsignedXdr, String period,
                                      BigDecimal amountUsd, BigDecimal amountXlm,
                                      BigDecimal xlmUsdRate, String memo, LocalDateTime expiresAt) {}

    public record PlanOrderStatusResponse(String orderId, String status, String period,
                                          BigDecimal amountUsd, BigDecimal amountXlm,
                                          String stellarTxHash, LocalDateTime completedAt) {}

    private final PlanOrderMongoRepository repository;
    private final MongoTemplate mongoTemplate;
    private final TenantConfigService tenantConfigService;
    private final PlatformBillingConfigReadRepository billingConfigRepository;
    private final StellarTransactionService stellarTxService;
    private final StellarConfig stellarConfig;
    private final PlatformConfig platformConfig;
    private final XlmUsdPriceService xlmUsdPriceService;
    private final PlanApplyClient planApplyClient;
    private final CompletedOrderClosing completedOrderClosing;

    public PlanOrderService(PlanOrderMongoRepository repository,
                            MongoTemplate mongoTemplate,
                            TenantConfigService tenantConfigService,
                            PlatformBillingConfigReadRepository billingConfigRepository,
                            StellarTransactionService stellarTxService,
                            StellarConfig stellarConfig,
                            PlatformConfig platformConfig,
                            XlmUsdPriceService xlmUsdPriceService,
                            PlanApplyClient planApplyClient,
                            CompletedOrderClosing completedOrderClosing) {
        this.repository = repository;
        this.mongoTemplate = mongoTemplate;
        this.tenantConfigService = tenantConfigService;
        this.billingConfigRepository = billingConfigRepository;
        this.stellarTxService = stellarTxService;
        this.stellarConfig = stellarConfig;
        this.platformConfig = platformConfig;
        this.xlmUsdPriceService = xlmUsdPriceService;
        this.planApplyClient = planApplyClient;
        this.completedOrderClosing = completedOrderClosing;
    }

    // ------------------------------------------------------------------ prepare

    public PreparePlanResponse prepare(String tenantId, String userId, String rawPeriod, String buyerWallet) {
        PlanPeriod period = parsePeriod(rawPeriod);
        if (buyerWallet == null || !STELLAR_PUBLIC_KEY.matcher(buyerWallet).matches()) {
            throw new IllegalArgumentException("Invalid buyer wallet");
        }

        TenantReadModel tenant = requireOwnedActiveTenant(tenantId, userId);

        // Existing-order hygiene: reuse a live PENDING order for the same
        // period+wallet, expire stale ones, and never allow a second payment
        // while an earlier one is not settled.
        List<PlanOrderDocument> unsettled = new ArrayList<>();
        PlanOrderDocument reusable = processExistingOrders(tenantId, userId, period, buyerWallet, unsettled);
        if (reusable != null) {
            requireNoSecondPayment(unsettled, reusable.getUnsignedXdr());
            return toPrepareResponse(reusable);
        }

        // Price is ALWAYS read server-side from the global billing config.
        PlatformBillingConfigReadModel cfg = billingConfigRepository
                .findById(PlatformBillingConfigReadModel.SINGLETON_ID)
                .orElseGet(PlatformBillingConfigReadModel::new);
        BigDecimal amountUsd = (period == PlanPeriod.YEARLY
                ? cfg.getPlanPriceYearlyUsd() : cfg.getPlanPriceMonthlyUsd())
                .setScale(2, RoundingMode.HALF_UP);

        var snapshot = xlmUsdPriceService.getPrice();
        BigDecimal rate = snapshot != null ? snapshot.price() : null;
        if (rate == null || rate.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalStateException("XLM/USD price unavailable — cannot process plan purchases");
        }
        BigDecimal totalXlm = amountUsd.divide(rate, 7, RoundingMode.CEILING);

        String platformWallet = platformConfig.getWallet();
        List<PaymentSplit> splits = List.of(new PaymentSplit(platformWallet, SplitRole.PLATFORM, ONE_HUNDRED));
        if (!stellarTxService.isAccountActiveCached(platformWallet)) {
            logger.error("Platform wallet not active on Stellar — plan purchases blocked: {}", platformWallet);
            throw new IllegalStateException("SPLIT_WALLET_NOT_ACTIVE");
        }

        String memo = "PRO " + (period == PlanPeriod.YEARLY ? "1Y" : "1M") + ": "
                + totalXlm.setScale(4, RoundingMode.DOWN).stripTrailingZeros().toPlainString() + " XLM";

        StellarTransactionService.BuildResult buildResult =
                stellarTxService.buildTransaction(buyerWallet, totalXlm, splits, memo);
        requireNoSecondPayment(unsettled, buildResult.unsignedXdr());

        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        PlanOrderDocument order = new PlanOrderDocument();
        order.setTenantId(tenantId);
        order.setOwnerOauthUserId(userId);
        order.setPeriod(period.name());
        order.setAmountUsd(amountUsd);
        order.setAmountXlm(totalXlm);
        order.setXlmUsdRate(rate);
        order.setStatus(OrderStatus.PENDING.name());
        order.setBuyerWallet(buyerWallet);
        order.setMemo(memo);
        order.setUnsignedXdr(buildResult.unsignedXdr());
        order.setIntegrityHash(buildResult.integrityHash());
        order.setStellarTxHash(buildResult.txHash());
        order.setExpiresAt(now.plusSeconds(stellarConfig.getTxTimeoutSeconds()));

        PlanOrderDocument saved = repository.save(order);
        logger.info("Plan order prepared: orderId={}, tenant={}, period={}, amount=${} ({} XLM)",
                saved.getId(), tenantId, period, amountUsd.toPlainString(), totalXlm.toPlainString());
        return toPrepareResponse(saved);
    }

    // ------------------------------------------------------------------ submit

    public PlanOrderStatusResponse submit(String tenantId, String userId, String orderId, String signedXdr) {
        if (orderId == null || orderId.isBlank() || signedXdr == null || signedXdr.isBlank()) {
            throw new IllegalArgumentException("orderId and signedXdr are required");
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

        // 1. Atomic CAS lock PENDING → PROCESSING (tenant + owner + expiry enforced).
        Query lock = Query.query(Criteria.where("_id").is(orderId)
                .and("tenantId").is(tenantId)
                .and("ownerOauthUserId").is(userId)
                .and("status").is(OrderStatus.PENDING.name())
                .and("expiresAt").gt(now));
        Update toProcessing = new Update()
                .set("status", OrderStatus.PROCESSING.name())
                .set("signedXdr", signedXdr);
        PlanOrderDocument order = mongoTemplate.findAndModify(lock, toProcessing, RETURN_NEW, PlanOrderDocument.class);
        if (order == null) {
            throw explainLockFailure(tenantId, userId, orderId, now);
        }

        // 2. Strict verification of the signed XDR against the persisted order.
        final org.stellar.sdk.Transaction transaction;
        try {
            transaction = stellarTxService.verifySignedXdrAgainstOrder(signedXdr, toFacade(order));
        } catch (SecurityException e) {
            transition(orderId, OrderStatus.PROCESSING, OrderStatus.FAILED);
            logger.error("Plan order: rejected tampered/mismatched signed XDR: orderId={}: {}",
                    orderId, e.getMessage());
            throw new IllegalArgumentException("Signed transaction does not match the prepared order");
        }

        String txHash = order.getStellarTxHash();

        // 3. Anti-replay: one tx hash pays for a plan at most once.
        if (repository.existsByStatusAndStellarTxHashAndIdNot(OrderStatus.COMPLETED.name(),
                CompletedTxHashIndex.canonical(txHash), orderId)) {
            transition(orderId, OrderStatus.PROCESSING, OrderStatus.FAILED);
            logger.error("Plan order replay blocked: txHash={} already consumed (orderId={})", txHash, orderId);
            throw new IllegalStateException("Transaction hash already used by a completed order");
        }

        // Last check before charging, with the order already locked: see
        // PaymentService.requireDeliverableOnce.
        if (anotherOrderMayCharge(order, now)) {
            transition(orderId, OrderStatus.PROCESSING, OrderStatus.FAILED);
            logger.warn("Plan payment refused before charging the owner: another order may charge them, orderId={}", orderId);
            throw new IllegalStateException(PaymentService.PAYMENT_IN_PROGRESS);
        }

        // 4. Submit and confirm on-chain — Horizon is the only source of truth.
        StellarTransactionService.SubmissionOutcome outcome = stellarTxService.submitTransaction(transaction);
        if (outcome == StellarTransactionService.SubmissionOutcome.REJECTED) {
            transition(orderId, OrderStatus.PROCESSING, OrderStatus.FAILED);
            throw new RuntimeException("Payment failed: transaction rejected by the Stellar network");
        }
        ChainVerdict verdict = confirmOnChainWithRetry(txHash, order,
                outcome == StellarTransactionService.SubmissionOutcome.UNKNOWN);
        if (verdict.isUnpaidForGood()) {
            transition(orderId, OrderStatus.PROCESSING, OrderStatus.FAILED);
            throw new RuntimeException("Payment failed: transaction rejected by the Stellar network");
        }
        if (verdict != ChainVerdict.CONFIRMED) {
            // Not confirmed is not failed: the order stays PROCESSING and the
            // reconciliation watchdog gets it to a verdict of the chain.
            scheduleReconciliation(orderId, LocalDateTime.now(ZoneOffset.UTC));
            logger.warn("Plan payment not confirmed yet, left to reconciliation: orderId={}, txHash={}, verdict={}",
                    orderId, txHash, verdict);
            return toStatusResponse(order);
        }

        // 5. CAS PROCESSING → COMPLETED, then hand off to admin-api (best effort —
        // the sweep is the safety net; the money is already on-chain). The same
        // write enforces that the tx hash pays for a single COMPLETED plan order.
        final PlanOrderDocument completed;
        try {
            completed = completeOrder(orderId, OrderStatus.PROCESSING, txHash, true);
        } catch (TxHashAlreadyConsumedException e) {
            transition(orderId, OrderStatus.PROCESSING, OrderStatus.FAILED);
            logger.error("{} — plan order replay blocked at completion: txHash={} already backs another "
                    + "COMPLETED plan order (orderId={})", PaymentService.TX_HASH_CONSUMED_MARKER, txHash, orderId);
            throw new IllegalStateException("Transaction hash already used by a completed order");
        } catch (OrderClosingUnavailableException e) {
            // Confirmed on-chain but not completable right now: the order stays
            // PROCESSING and reconciliation completes it.
            logger.error("{} — plan payment confirmed on-chain but not completed: orderId={}, txHash={}: {}",
                    PaymentService.CLOSING_UNAVAILABLE_MARKER, orderId, txHash, e.getMessage());
            return toStatusResponse(order);
        }
        if (completed == null) {
            throw new IllegalStateException("Order state changed concurrently during completion");
        }
        notifyApply(orderId);

        logger.info("Plan order completed: orderId={}, tenant={}, period={}, txHash={}",
                orderId, tenantId, completed.getPeriod(), txHash);
        return toStatusResponse(completed);
    }

    // ------------------------------------------------------------------ status

    public PlanOrderStatusResponse getOrderStatus(String tenantId, String userId, String orderId) {
        PlanOrderDocument order = repository.findByIdAndTenantIdAndOwnerOauthUserId(orderId, tenantId, userId)
                .orElseThrow(() -> new IllegalArgumentException("Order not found"));
        return toStatusResponse(order);
    }

    // ------------------------------------------------------------------ internals

    private TenantReadModel requireOwnedActiveTenant(String tenantId, String userId) {
        TenantReadModel tenant = tenantConfigService.findActiveBySubdomain(tenantId)
                .orElseThrow(() -> new IllegalArgumentException("Tenant not found"));
        if (tenant.getOwnerOauthUserId() == null || !tenant.getOwnerOauthUserId().equals(userId)) {
            throw new IllegalArgumentException("PLAN_OWNER_ONLY");
        }
        return tenant;
    }

    /**
     * Handles pre-existing orders before creating a new one (same rules as
     * PaymentService.processExistingOrders, except that a COMPLETED order only
     * blocks for {@link #JUST_PAID_MINUTES}: renewals are legitimate repeat
     * purchases). At most one PENDING order stays payable.
     *
     * @param unsettled receives the orders the new transaction must exclude
     * @return a live PENDING order to reuse, or null
     */
    private PlanOrderDocument processExistingOrders(String tenantId, String userId, PlanPeriod period,
                                                    String buyerWallet, List<PlanOrderDocument> unsettled) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        List<PlanOrderDocument> open = repository.findByTenantIdAndOwnerOauthUserIdAndStatusIn(
                tenantId, userId,
                List.of(OrderStatus.PENDING.name(), OrderStatus.PROCESSING.name(),
                        OrderStatus.FAILED.name(), OrderStatus.EXPIRED.name()));
        // After the listing: an order completed in between is missing there, but not here.
        if (tellOfPaymentsNotSeen(tenantId, userId, now)) {
            logger.info("New plan purchase refused once: the owner may not know that an earlier one went through, "
                    + "tenantId={}", tenantId);
            throw new IllegalStateException(PaymentService.PREVIOUS_PAYMENT_COMPLETED);
        }
        if (hasJustPaid(tenantId, userId, now)) {
            logger.warn("New plan purchase refused right after a completed one: tenantId={}", tenantId);
            throw new IllegalStateException(PaymentService.PAYMENT_IN_PROGRESS);
        }
        PlanOrderDocument reusable = null;
        for (PlanOrderDocument existing : open) {
            if (OrderStatus.PENDING.name().equals(existing.getStatus())) {
                boolean live = existing.getExpiresAt() != null && existing.getExpiresAt().isAfter(now);
                if (live && existing.getPeriod().equals(period.name())
                        && buyerWallet.equals(existing.getBuyerWallet())) {
                    reusable = existing;
                } else if (!transition(existing.getId(), OrderStatus.PENDING, OrderStatus.EXPIRED)) {
                    // Stale, or superseded by this request: it must not stay payable.
                    // It left PENDING meanwhile, so it may have just been submitted.
                    throw new IllegalStateException(PaymentService.PAYMENT_IN_PROGRESS);
                }
                continue;
            }
            if (OrderStatus.EXPIRED.name().equals(existing.getStatus()) && !isClosingNotFinal(existing)) {
                continue; // never submitted, or settled for good
            }
            switch (reconcile(existing)) {
                case FINALIZED_NOT_ON_CHAIN -> { /* closed as unpaid — a new purchase may proceed */ }
                case CLOSED_NOT_UNANIMOUSLY -> unsettled.add(existing);
                // COMPLETED: the owner came back to pay for what was already paid.
                // Stop here; once they see the plan applied, a renewal is a new decision.
                case COMPLETED, CLOSING_UNAVAILABLE ->
                        throw new IllegalStateException(PaymentService.PAYMENT_IN_PROGRESS);
                case IN_FLIGHT, UNREADABLE -> {
                    if (OrderStatus.PROCESSING.name().equals(existing.getStatus())) {
                        throw new IllegalStateException(PaymentService.PAYMENT_IN_PROGRESS);
                    }
                    unsettled.add(existing);
                }
            }
        }
        return reusable;
    }

    /**
     * Whether the owner may not know that a payment of theirs went through, and
     * they are told now: it is refused only once, and paying again is then their
     * decision. One confirmed behind their back, after an answer that did not say
     * so, is told however late they come back; one that was answered as completed,
     * for {@link #UNSEEN_COMPLETION_HOURS}.
     */
    private boolean tellOfPaymentsNotSeen(String tenantId, String userId, LocalDateTime now) {
        return mongoTemplate.updateMulti(Query.query(Criteria.where("tenantId").is(tenantId)
                        .and("ownerOauthUserId").is(userId)
                        .and("status").is(OrderStatus.COMPLETED.name())
                        .orOperator(Criteria.where("ownerInformed").is(false),
                                Criteria.where("ownerInformed").is(null)
                                        .and("completedAt").gt(now.minusHours(UNSEEN_COMPLETION_HOURS)))),
                new Update().set("ownerInformed", true), PlanOrderDocument.class).getModifiedCount() > 0;
    }

    private boolean hasJustPaid(String tenantId, String userId, LocalDateTime now) {
        return mongoTemplate.exists(Query.query(Criteria.where("tenantId").is(tenantId)
                .and("ownerOauthUserId").is(userId)
                .and("status").is(OrderStatus.COMPLETED.name())
                .and("completedAt").gt(now.minusMinutes(JUST_PAID_MINUTES))), PlanOrderDocument.class);
    }

    /** Whether the owner has just paid, or another submitted order of theirs could still be applied besides this one. */
    private boolean anotherOrderMayCharge(PlanOrderDocument order, LocalDateTime now) {
        List<PlanOrderDocument> submitted = repository.findByTenantIdAndOwnerOauthUserIdAndStatusIn(
                order.getTenantId(), order.getOwnerOauthUserId(),
                List.of(OrderStatus.PROCESSING.name(), OrderStatus.FAILED.name(), OrderStatus.EXPIRED.name()));
        LocalDateTime preparedAt = order.getExpiresAt().minusSeconds(stellarConfig.getTxTimeoutSeconds());
        return hasJustPaid(order.getTenantId(), order.getOwnerOauthUserId(), now) || submitted.stream()
                .filter(o -> !o.getId().equals(order.getId()))
                .filter(o -> !OrderStatus.EXPIRED.name().equals(o.getStatus()) || isClosingNotFinal(o)
                        && PaymentService.closedUnnoticed(o.getChainVerdictAt(), preparedAt))
                .anyMatch(o -> !stellarTxService.areMutuallyExclusive(o.getUnsignedXdr(), order.getUnsignedXdr()));
    }

    /** See PaymentService.requireNoSecondPayment. */
    private void requireNoSecondPayment(List<PlanOrderDocument> unsettled, String unsignedXdr) {
        for (PlanOrderDocument order : unsettled) {
            if (!stellarTxService.areMutuallyExclusive(order.getUnsignedXdr(), unsignedXdr)) {
                logger.warn("New plan purchase refused while an earlier payment is unsettled: orderId={}, txHash={}",
                        order.getId(), order.getStellarTxHash());
                throw new IllegalStateException(PaymentService.PAYMENT_IN_PROGRESS);
            }
        }
    }

    // ------------------------------------------------------------------ reconciliation

    /**
     * Plan orders that reached submission, have no settled payment and are due
     * for a check: same rules as {@code OrderRepository.findAwaitingChainVerdict}.
     */
    public List<PlanOrderDocument> findAwaitingChainVerdict(LocalDateTime now, LocalDateTime windowClosedBefore,
                                                            int limit) {
        return findDue(new Criteria().orOperator(
                Criteria.where("status").is(OrderStatus.FAILED.name()),
                Criteria.where("status").is(OrderStatus.PROCESSING.name()).and("expiresAt").lt(windowClosedBefore),
                Criteria.where("status").is(OrderStatus.PROCESSING.name()).and("nextReconcileAt").ne(null)), now, limit);
    }

    /** Closed plan orders due for a check: same rules as {@code OrderRepository.findExpiredToCheckAgain}. */
    public List<PlanOrderDocument> findExpiredToCheckAgain(LocalDateTime now, boolean includeWithoutVerdict,
                                                           int limit) {
        Criteria notFinal = Criteria.where("status").is(OrderStatus.EXPIRED.name())
                .and("signedXdr").ne(null)
                .orOperator(Criteria.where("chainVerdictAt").is(null), Criteria.where("nextReconcileAt").ne(null));
        return findDue(includeWithoutVerdict ? notFinal : notFinal.and("chainVerdictAt").ne(null), now, limit);
    }

    private List<PlanOrderDocument> findDue(Criteria awaiting, LocalDateTime now, int limit) {
        Criteria due = new Criteria().orOperator(
                Criteria.where("nextReconcileAt").is(null), Criteria.where("nextReconcileAt").lte(now));
        return mongoTemplate.find(
                Query.query(new Criteria().andOperator(awaiting, due))
                        .with(Sort.by(Sort.Direction.ASC, "nextReconcileAt", "expiresAt"))
                        .limit(limit),
                PlanOrderDocument.class);
    }

    public void scheduleReconciliation(String orderId, LocalDateTime nextReconcileAt) {
        mongoTemplate.updateFirst(Query.query(Criteria.where("_id").is(orderId)),
                new Update().set("nextReconcileAt", nextReconcileAt), PlanOrderDocument.class);
    }

    /**
     * Gets a submitted plan order to the state the chain dictates (see
     * PaymentService.reconcileOrder): paid → COMPLETED and applied; proven
     * unpaid → EXPIRED; otherwise untouched.
     */
    public ReconcileOutcome reconcile(PlanOrderDocument order) {
        OrderStatus status = OrderStatus.valueOf(order.getStatus());
        if (status != OrderStatus.PROCESSING && status != OrderStatus.FAILED
                && !(status == OrderStatus.EXPIRED && isClosingNotFinal(order))) {
            throw new IllegalArgumentException(
                    "Only submitted plan orders without a final verdict can be reconciled (orderId="
                            + order.getId() + ", status=" + status + ")");
        }
        String orderId = order.getId();
        String txHash = order.getStellarTxHash();
        ChainVerdict verdict = stellarTxService.verifyTransactionOnChain(txHash, toFacade(order));
        if (verdict == ChainVerdict.CONFIRMED) {
            final PlanOrderDocument completed;
            try {
                completed = completeOrder(orderId, status, txHash, false);
            } catch (TxHashAlreadyConsumedException e) {
                // This payment already paid for a plan once: closed without effect.
                logger.error("{} — plan order reconciliation: txHash={} already backs another COMPLETED plan "
                        + "order — expiring orderId={}", PaymentService.TX_HASH_CONSUMED_MARKER, txHash, orderId);
                closeUnpaid(orderId, status, LocalDateTime.now(ZoneOffset.UTC), null);
                return ReconcileOutcome.FINALIZED_NOT_ON_CHAIN;
            } catch (OrderClosingUnavailableException e) {
                logger.error("{} — plan order reconciliation: payment confirmed on-chain but not completed: "
                        + "orderId={}: {}", PaymentService.CLOSING_UNAVAILABLE_MARKER, orderId, e.getMessage());
                return ReconcileOutcome.CLOSING_UNAVAILABLE;
            }
            if (completed == null) {
                return ReconcileOutcome.IN_FLIGHT; // another thread moved it; the next check sees the result
            }
            logger.warn("Plan order reconciliation: recovered confirmed payment orderId={}, previousStatus={}",
                    orderId, status);
            if (order.getChainVerdictAt() != null) {
                logger.error("{} planOrderId={} txHash={} closedAt={}: the Horizon nodes had given a false proof of "
                        + "absence", PaymentService.FOUND_AFTER_CLOSING_MARKER, orderId, txHash, order.getChainVerdictAt());
            }
            notifyApply(orderId);
            return ReconcileOutcome.COMPLETED;
        }
        if (!verdict.isUnpaidForGood()) {
            return verdict == ChainVerdict.UNREADABLE ? ReconcileOutcome.UNREADABLE : ReconcileOutcome.IN_FLIGHT;
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        LocalDateTime provenAt = order.getChainVerdictAt() != null ? order.getChainVerdictAt() : now;
        LocalDateTime nextCheck = PaymentService.nextAbsenceCheck(verdict, provenAt, now);
        ReconcileOutcome closed = PaymentService.closingOutcome(verdict, nextCheck);
        if (!closeUnpaid(orderId, status, provenAt, nextCheck)) {
            return PaymentService.afterLosingTheClosing(repository.findById(orderId)
                    .map(o -> OrderStatus.valueOf(o.getStatus())).orElse(null), closed);
        }
        logger.info("Plan order closed as unpaid: orderId={}, txHash={}, verdict={}", orderId, txHash, verdict);
        return closed;
    }

    /** See {@code OrderRepository.tryCloseUnpaid}. */
    private boolean closeUnpaid(String orderId, OrderStatus from, LocalDateTime verdictAt, LocalDateTime nextCheckAt) {
        Query q = Query.query(Criteria.where("_id").is(orderId).and("status").is(from.name()));
        Update closing = new Update()
                .set("status", OrderStatus.EXPIRED.name())
                .set("chainVerdictAt", verdictAt);
        if (nextCheckAt != null) {
            closing.set("nextReconcileAt", nextCheckAt);
        } else {
            closing.unset("nextReconcileAt");
        }
        return mongoTemplate.updateFirst(q, closing, PlanOrderDocument.class).getMatchedCount() == 1;
    }

    private static boolean isClosingNotFinal(PlanOrderDocument order) {
        return PaymentService.isClosingNotFinal(
                order.getSignedXdr(), order.getChainVerdictAt(), order.getNextReconcileAt());
    }

    /** Mirrors PaymentService.confirmOnChainWithRetry. */
    private ChainVerdict confirmOnChainWithRetry(String txHash, PlanOrderDocument order, boolean ambiguousOutcome) {
        int attempts = ambiguousOutcome ? ONCHAIN_VERIFY_MAX_ATTEMPTS : ONCHAIN_VERIFY_CONFIRMED_ATTEMPTS;
        Order facade = toFacade(order);
        ChainVerdict verdict = ChainVerdict.UNREADABLE;
        for (int i = 0; i < attempts; i++) {
            if (i > 0) {
                try {
                    Thread.sleep(ONCHAIN_VERIFY_DELAY_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return verdict;
                }
            }
            verdict = stellarTxService.verifyTransactionOnChain(txHash, facade);
            if (verdict == ChainVerdict.CONFIRMED || verdict.isUnpaidForGood()) {
                return verdict;
            }
        }
        return verdict;
    }

    /**
     * Adapter so the plan order can flow through the exact XDR-verification and
     * on-chain-confirmation code paths audited for content purchases (they only
     * read hash, prepared transaction, buyer wallet, memo, amount, expiry and split snapshot).
     */
    private Order toFacade(PlanOrderDocument doc) {
        Order facade = new Order();
        facade.setId(doc.getId());
        facade.setStellarTxHash(doc.getStellarTxHash());
        facade.setBuyerWallet(doc.getBuyerWallet());
        facade.setUnsignedXdr(doc.getUnsignedXdr());
        facade.setMemo(doc.getMemo());
        facade.setAmountXlm(doc.getAmountXlm());
        facade.setExpiresAt(doc.getExpiresAt());
        facade.setPaymentSplits(List.of(
                new PaymentSplit(platformConfig.getWallet(), SplitRole.PLATFORM, ONE_HUNDRED)));
        return facade;
    }

    /** @return whether the order was still in {@code from} */
    private boolean transition(String orderId, OrderStatus from, OrderStatus to) {
        Query q = Query.query(Criteria.where("_id").is(orderId).and("status").is(from.name()));
        return mongoTemplate.findAndModify(q, new Update().set("status", to.name()), RETURN_NEW,
                PlanOrderDocument.class) != null;
    }

    /**
     * Completes the order through the one write that enforces hash uniqueness
     * (EL-PAY-001); the hash is stored in its canonical form.
     *
     * @param ownerIsWaiting whether the owner gets this outcome as the answer to their payment
     * @return the completed order, or {@code null} when it was no longer in {@code from}
     */
    private PlanOrderDocument completeOrder(String orderId, OrderStatus from, String txHash, boolean ownerIsWaiting) {
        Query q = Query.query(Criteria.where("_id").is(orderId).and("status").is(from.name()));
        Update u = new Update()
                .set("status", OrderStatus.COMPLETED.name())
                .set("stellarTxHash", CompletedTxHashIndex.canonical(txHash))
                .set("completedAt", LocalDateTime.now(ZoneOffset.UTC))
                .unset("chainVerdictAt")
                .unset("nextReconcileAt");
        if (!ownerIsWaiting) {
            u.set("ownerInformed", false);
        }
        return completedOrderClosing
                .complete(CompletedTxHashIndex.PLAN_ORDERS, orderId, q, u, PlanOrderDocument.class)
                .orElse(null);
    }

    private void notifyApply(String orderId) {
        try {
            planApplyClient.apply(orderId);
        } catch (RuntimeException e) {
            logger.warn("Plan apply callback failed for order {} (sweep will retry): {}", orderId, e.getMessage());
        }
    }

    private RuntimeException explainLockFailure(String tenantId, String userId, String orderId, LocalDateTime now) {
        PlanOrderDocument existing = repository.findByIdAndTenantIdAndOwnerOauthUserId(orderId, tenantId, userId)
                .orElse(null);
        if (existing == null) {
            return new IllegalArgumentException("Order not found");
        }
        if (OrderStatus.PENDING.name().equals(existing.getStatus())
                && existing.getExpiresAt() != null && !existing.getExpiresAt().isAfter(now)) {
            transition(orderId, OrderStatus.PENDING, OrderStatus.EXPIRED);
            return new IllegalStateException("Order has expired");
        }
        return new IllegalStateException("Order is not in PENDING state (current: " + existing.getStatus() + ")");
    }

    private static PlanPeriod parsePeriod(String raw) {
        try {
            return PlanPeriod.valueOf(raw == null ? "" : raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("period must be MONTHLY or YEARLY");
        }
    }

    private static PreparePlanResponse toPrepareResponse(PlanOrderDocument o) {
        return new PreparePlanResponse(o.getId(), o.getUnsignedXdr(), o.getPeriod(),
                o.getAmountUsd(), o.getAmountXlm(), o.getXlmUsdRate(), o.getMemo(), o.getExpiresAt());
    }

    private static PlanOrderStatusResponse toStatusResponse(PlanOrderDocument o) {
        return new PlanOrderStatusResponse(o.getId(), o.getStatus(), o.getPeriod(),
                o.getAmountUsd(), o.getAmountXlm(), o.getStellarTxHash(), o.getCompletedAt());
    }
}
