package org.earnlumens.mediastore.application.payment;

import org.earnlumens.mediastore.domain.media.dto.request.PreparePaymentRequest;
import org.earnlumens.mediastore.domain.media.dto.request.PrepareFastPassRequest;
import org.earnlumens.mediastore.domain.media.dto.request.PreparePublishFeeRequest;
import org.earnlumens.mediastore.domain.media.dto.request.PrepareTipRequest;
import org.earnlumens.mediastore.domain.media.dto.request.SubmitPaymentRequest;
import org.earnlumens.mediastore.domain.media.dto.response.PreparePaymentResponse;
import org.earnlumens.mediastore.domain.media.dto.response.SubmitPaymentResponse;
import org.earnlumens.mediastore.domain.media.exception.OrderClosingUnavailableException;
import org.earnlumens.mediastore.domain.media.exception.TxHashAlreadyConsumedException;
import org.earnlumens.mediastore.domain.media.model.*;
import org.earnlumens.mediastore.domain.media.repository.CollectionRepository;
import org.earnlumens.mediastore.domain.media.repository.EntitlementRepository;
import org.earnlumens.mediastore.domain.media.repository.EntryRepository;
import org.earnlumens.mediastore.domain.media.repository.OrderRepository;
import org.earnlumens.mediastore.infrastructure.config.StellarConfig;
import org.earnlumens.mediastore.infrastructure.external.pricing.XlmUsdPriceService;
import org.earnlumens.mediastore.infrastructure.franchise.read.FranchiseReadModel;
import org.earnlumens.mediastore.infrastructure.franchise.read.FranchiseReadRepository;
import org.earnlumens.mediastore.infrastructure.tenant.TenantResolver;
import org.earnlumens.mediastore.infrastructure.tenant.read.TenantConfigService;
import org.earnlumens.mediastore.infrastructure.tenant.read.TenantReadModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

import org.earnlumens.mediastore.infrastructure.config.PlatformConfig;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Orchestrates the two-phase payment flow:
 *   1. prepare() — validates entry, builds Stellar tx, persists PENDING order
 *   2. submit()  — verifies XDR integrity, submits, confirms on-chain, creates entitlement
 *
 * Security invariants:
 *   - Prices and splits are ALWAYS read from the database, never from the client.
 *   - The signed XDR is cryptographically matched (tx hash) against the prepared
 *     transaction, and amount/asset/destination/memo are contrasted field-by-field
 *     against the persisted order BEFORE submission.
 *   - Only the backend submits transactions to the Stellar network, and an order
 *     is only COMPLETED after Horizon confirms the exact tx hash on-chain.
 *   - State transitions are atomic compare-and-swap operations (race-condition safe).
 *   - A Stellar tx hash can unlock content at most once (anti-replay).
 *   - Owner cannot purchase their own content.
 *   - Duplicate purchases are rejected (unique index on userId + entryId).
 */
@Service
public class PaymentService {

    private static final Logger logger = LoggerFactory.getLogger(PaymentService.class);

    private static final BigDecimal ONE_HUNDRED = new BigDecimal("100.00");

    /**
     * H7 (400): the tenant has a commission configured but no payable wallet
     * (missing, blank or no longer active on Stellar), or a secondary tenant
     * has no payout wallet for publishing payments. Fail-closed: no order,
     * no XDR. Operator misconfiguration — never the buyer's fault.
     */
    public static final String TENANT_PAYOUT_UNCONFIGURED = "TENANT_PAYOUT_UNCONFIGURED";

    /** Tip amount bounds (USD) — the single price input accepted from the client, strictly enforced server-side. */
    private static final BigDecimal TIP_MIN_USD = new BigDecimal("0.25");
    private static final BigDecimal TIP_MAX_USD = new BigDecimal("100.00");
    /** How many of the creator's most recent items to scan for a payout wallet when tipping free content. */
    private static final int TIP_WALLET_LOOKUP_SCAN = 50;

    /** On-chain confirmation polling for ambiguous Horizon submissions. */
    private static final int ONCHAIN_VERIFY_MAX_ATTEMPTS = 10;
    /** On-chain confirmation attempts when Horizon already reported success (covers brief Horizon flaps). */
    private static final int ONCHAIN_VERIFY_CONFIRMED_ATTEMPTS = 4;
    private static final long ONCHAIN_VERIFY_DELAY_MS = 2_000L;

    /**
     * Safety margin after an order's tx window ({@code expiresAt} = timebounds
     * maxTime) before reconciliation may issue a final verdict. Covers ledger
     * close lag plus the worst-case lifetime of an in-flight submit thread, so
     * the watchdog never races a live submission.
     */
    static final long RECONCILE_GRACE_SECONDS = 120L;

    /** Stable log marker: a completion was refused because the tx hash already backs a COMPLETED order. */
    public static final String TX_HASH_CONSUMED_MARKER = "TX_HASH_ALREADY_CONSUMED";

    /** Stable log marker: a confirmed payment could not be completed (uniqueness guarantee not in place). */
    public static final String CLOSING_UNAVAILABLE_MARKER = "ORDER_CLOSING_UNAVAILABLE";

    private final EntryRepository entryRepository;
    private final CollectionRepository collectionRepository;
    private final OrderRepository orderRepository;
    private final EntitlementRepository entitlementRepository;
    private final StellarTransactionService stellarTxService;
    private final StellarConfig stellarConfig;
    private final PlatformConfig platformConfig;
    private final XlmUsdPriceService xlmUsdPriceService;
    private final TenantConfigService tenantConfigService;
    private final FranchiseReadRepository franchiseReadRepository;
    private final org.earnlumens.mediastore.infrastructure.reseller.ResellerLinkRepository resellerLinkRepository;
    private final org.earnlumens.mediastore.application.publishing.PublishingQueueService publishingQueueService;

    public PaymentService(EntryRepository entryRepository,
                          CollectionRepository collectionRepository,
                          OrderRepository orderRepository,
                          EntitlementRepository entitlementRepository,
                          StellarTransactionService stellarTxService,
                          StellarConfig stellarConfig,
                          PlatformConfig platformConfig,
                          XlmUsdPriceService xlmUsdPriceService,
                          TenantConfigService tenantConfigService,
                          FranchiseReadRepository franchiseReadRepository,
                          org.earnlumens.mediastore.infrastructure.reseller.ResellerLinkRepository resellerLinkRepository,
                          org.earnlumens.mediastore.application.publishing.PublishingQueueService publishingQueueService) {
        this.entryRepository = entryRepository;
        this.collectionRepository = collectionRepository;
        this.orderRepository = orderRepository;
        this.entitlementRepository = entitlementRepository;
        this.stellarTxService = stellarTxService;
        this.stellarConfig = stellarConfig;
        this.platformConfig = platformConfig;
        this.xlmUsdPriceService = xlmUsdPriceService;
        this.tenantConfigService = tenantConfigService;
        this.franchiseReadRepository = franchiseReadRepository;
        this.resellerLinkRepository = resellerLinkRepository;
        this.publishingQueueService = publishingQueueService;
    }

    /**
     * Phase 1: Prepare a payment transaction.
     * Builds an unsigned Stellar XDR and stores a PENDING order.
     * Supports both entry and collection purchases.
     */
    public PreparePaymentResponse prepare(String tenantId, String userId, PreparePaymentRequest request) {
        String entryId = request.entryId();
        String collectionId = request.collectionId();
        String buyerWallet = request.buyerWallet();

        boolean isCollectionPurchase = collectionId != null && !collectionId.isBlank();
        boolean isEntryPurchase = entryId != null && !entryId.isBlank();

        if (!isCollectionPurchase && !isEntryPurchase) {
            throw new IllegalArgumentException("Either entryId or collectionId is required");
        }
        if (isCollectionPurchase && isEntryPurchase) {
            throw new IllegalArgumentException("Cannot specify both entryId and collectionId");
        }

        // Resolve target properties
        String sellerId;
        BigDecimal totalXlm;
        BigDecimal originalAmountUsd = null;
        BigDecimal xlmUsdRate = null;
        String priceCurrency;
        List<PaymentSplit> targetSplits;
        // The purchased entry, kept in scope so reseller attribution can read its
        // live commission after the franchise block. Null for collection buys.
        Entry purchasedEntry = null;

        if (isCollectionPurchase) {
            // ── Collection purchase ──
            Collection collection = collectionRepository.findByTenantIdAndId(tenantId, collectionId)
                    .orElseThrow(() -> new IllegalArgumentException("Collection not found"));

            if (!collection.isPaid()) {
                throw new IllegalArgumentException("Collection is not paid content");
            }
            if (collection.getStatus() != CollectionStatus.PUBLISHED) {
                throw new IllegalArgumentException("Collection is not published");
            }
            if (userId.equals(collection.getUserId())) {
                throw new IllegalArgumentException("Cannot purchase your own content");
            }

            sellerId = collection.getUserId();
            priceCurrency = collection.getPriceCurrency() != null
                    ? collection.getPriceCurrency().name() : "XLM";
            targetSplits = collection.getPaymentSplits();

            if (targetSplits == null || targetSplits.isEmpty()) {
                throw new IllegalArgumentException("Collection has no payment splits configured");
            }

            if (collection.getPriceCurrency() == PriceCurrency.USD) {
                BigDecimal usdAmount = collection.getPriceUsd();
                if (usdAmount == null || usdAmount.compareTo(BigDecimal.ZERO) <= 0) {
                    throw new IllegalArgumentException("Collection has no valid USD price");
                }
                var snapshot = xlmUsdPriceService.getPrice();
                BigDecimal rate = snapshot != null ? snapshot.price() : null;
                if (rate == null || rate.compareTo(BigDecimal.ZERO) <= 0) {
                    throw new IllegalStateException("XLM/USD price unavailable — cannot process USD payments");
                }
                totalXlm = usdAmount.divide(rate, 7, RoundingMode.CEILING);
                originalAmountUsd = usdAmount;
                xlmUsdRate = rate;
            } else {
                totalXlm = collection.getPriceXlm();
                if (totalXlm == null || totalXlm.compareTo(BigDecimal.ZERO) <= 0) {
                    throw new IllegalArgumentException("Collection has no valid price");
                }
            }

            // Check for existing PURCHASE orders only — TIP orders on the same
            // collection are context, not purchases (H10).
            List<Order> existingOrders = orderRepository.findAllByTenantIdAndUserIdAndTargetTypeAndCollectionId(
                    tenantId, userId, TargetType.COLLECTION, collectionId);
            Order reusableOrder = processExistingOrders(existingOrders);
            if (reusableOrder != null) {
                return toResponse(reusableOrder);
            }
        } else {
            // ── Entry purchase (existing logic) ──
            Entry entry = entryRepository.findByTenantIdAndId(tenantId, entryId)
                    .orElseThrow(() -> new IllegalArgumentException("Entry not found"));
            purchasedEntry = entry;

            if (!entry.isPaid()) {
                throw new IllegalArgumentException("Entry is not paid content");
            }
            if (entry.getStatus() != EntryStatus.PUBLISHED) {
                throw new IllegalArgumentException("Entry is not published");
            }
            if (userId.equals(entry.getUserId())) {
                throw new IllegalArgumentException("Cannot purchase your own content");
            }

            sellerId = entry.getUserId();
            priceCurrency = entry.getPriceCurrency() != null
                    ? entry.getPriceCurrency().name() : "XLM";
            targetSplits = entry.getPaymentSplits();

            if (targetSplits == null || targetSplits.isEmpty()) {
                throw new IllegalArgumentException("Entry has no payment splits configured");
            }

            if (entry.getPriceCurrency() == PriceCurrency.USD) {
                BigDecimal usdAmount = entry.getPriceUsd();
                if (usdAmount == null || usdAmount.compareTo(BigDecimal.ZERO) <= 0) {
                    throw new IllegalArgumentException("Entry has no valid USD price");
                }
                var snapshot = xlmUsdPriceService.getPrice();
                BigDecimal rate = snapshot != null ? snapshot.price() : null;
                if (rate == null || rate.compareTo(BigDecimal.ZERO) <= 0) {
                    throw new IllegalStateException("XLM/USD price unavailable — cannot process USD payments");
                }
                totalXlm = usdAmount.divide(rate, 7, RoundingMode.CEILING);
                originalAmountUsd = usdAmount;
                xlmUsdRate = rate;
                logger.info("USD→XLM conversion: ${} / {} = {} XLM",
                        usdAmount.toPlainString(), rate.toPlainString(), totalXlm.toPlainString());
            } else {
                totalXlm = entry.getPriceXlm();
                if (totalXlm == null || totalXlm.compareTo(BigDecimal.ZERO) <= 0) {
                    throw new IllegalArgumentException("Entry has no valid price");
                }
            }

            // Check for existing PURCHASE orders only — TIP orders on the same
            // entry are context, not purchases (H10).
            List<Order> existingOrders = orderRepository.findAllByTenantIdAndUserIdAndTargetTypeAndEntryId(
                    tenantId, userId, TargetType.ENTRY, entryId);
            Order reusableOrder = processExistingOrders(existingOrders);
            if (reusableOrder != null) {
                return toResponse(reusableOrder);
            }
        }

        // Resolve the franchise storefront, if this purchase came through one
        // (/f/<slug>). An unknown or disabled franchise blocks the sale so a
        // taken-down beta cannot keep selling.
        FranchiseReadModel franchise = null;
        String franchiseSlug = request.franchiseSlug();
        if (franchiseSlug != null && !franchiseSlug.isBlank()) {
            franchise = franchiseReadRepository
                    .findByTenantIdAndSlug(tenantId, franchiseSlug.trim().toLowerCase())
                    .filter(FranchiseReadModel::isActive)
                    .orElseThrow(() -> new IllegalArgumentException("Franchise not available"));

            // A franchise owner buying through their own storefront would
            // effectively discount their purchase by the franchise commission.
            // Reject by USER identity (not wallet), so connecting a different
            // wallet in the same session cannot bypass the check.
            if (userId.equals(franchise.getOwnerOauthUserId())) {
                throw new IllegalArgumentException("FRANCHISE_SELF_PURCHASE");
            }
        }

        // Resolve the reseller attribution, if this purchase came through a
        // reseller link (?r=<code>). Attribution is dropped silently (the sale
        // still proceeds at the normal price) when the code is blank, invalid,
        // points at a different entry, the creator disabled resells, or the
        // buyer would be paying themselves (same user or same wallet).
        ResellerAttribution reseller = resolveReseller(
                tenantId, userId, buyerWallet, purchasedEntry, request.resellerCode());

        // Resolve the Original First royalty, if the purchased entry is a remix.
        // Automatic and transparent: the royalty percent is read live from the
        // ORIGINAL entry and carved out of the remixer's seller share. Dropped
        // silently when the original's wallet is missing or no longer active,
        // so a stale original can never block a legitimate purchase.
        OriginalAttribution original = resolveOriginal(tenantId, purchasedEntry);

        // Build the full payment splits (platform + optional tenant + seller/collaborator + franchise + original + reseller)
        List<PaymentSplit> splits = buildFullSplits(tenantId, targetSplits, franchise, reseller, original);

        // Defence in depth: every split destination was validated as an active
        // Stellar account when it was registered, but accounts can be merged or
        // removed afterwards. Re-validate (cached + fail-open) BEFORE the buyer
        // signs, so a dead destination yields an actionable 400 here instead of
        // an op_no_destination failure after the user already signed.
        validateSplitWalletsActive(splits, tenantId, "PURCHASE",
                isCollectionPurchase ? collectionId : entryId);

        // Build the MEMO
        String memo = "TOTAL: " + formatXlmForMemo(totalXlm) + " XLM";

        // Build the unsigned Stellar transaction
        StellarTransactionService.BuildResult buildResult =
                stellarTxService.buildTransaction(buyerWallet, totalXlm, splits, memo);

        // Persist PENDING order
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        LocalDateTime expiresAt = now.plusSeconds(stellarConfig.getTxTimeoutSeconds());

        Order order = new Order();
        order.setTenantId(tenantId);
        order.setUserId(userId);
        order.setSellerId(sellerId);
        order.setFranchiseId(franchise != null ? franchise.getId() : null);
        order.setResellerId(reseller != null ? reseller.resellerUserId() : null);
        order.setOriginalCreatorId(original != null ? original.originalUserId() : null);
        order.setAmountXlm(totalXlm);
        order.setOriginalAmountUsd(originalAmountUsd);
        order.setXlmUsdRate(xlmUsdRate);
        order.setPriceCurrency(priceCurrency);
        order.setBuyerWallet(buyerWallet);
        order.setMemo(memo);
        order.setUnsignedXdr(buildResult.unsignedXdr());
        order.setIntegrityHash(buildResult.integrityHash());
        order.setStellarTxHash(buildResult.txHash());
        order.setStatus(OrderStatus.PENDING);
        order.setExpiresAt(expiresAt);
        order.setPaymentSplits(splits);

        if (isCollectionPurchase) {
            order.setTargetType(TargetType.COLLECTION);
            order.setCollectionId(collectionId);
        } else {
            order.setTargetType(TargetType.ENTRY);
            order.setEntryId(entryId);
        }

        Order saved = orderRepository.save(order);

        logger.info("Payment prepared: orderId={}, {}={}, buyer={}, total={} XLM",
                saved.getId(),
                isCollectionPurchase ? "collectionId" : "entryId",
                isCollectionPurchase ? collectionId : entryId,
                buyerWallet, totalXlm.toPlainString());

        return toResponse(saved);
    }

    /**
     * Phase 1 (TIP): Prepare a voluntary creator-support payment.
     *
     * <p>Reuses the exact audited transaction-building / split / verification
     * pipeline as a content purchase, with these tip-specific rules:
     * <ul>
     *   <li>The amount is chosen by the buyer in USD and is the ONLY price input
     *       accepted from the client — bounded to [0.25, 100.00] server-side and
     *       converted to XLM at the locked snapshot rate.</li>
     *   <li>Any PUBLISHED entry/collection can be tipped (paid or free); the
     *       target's {@code isPaid} flag is irrelevant.</li>
     *   <li>The recipient is the creator's payout wallet (the content's
     *       {@code sellerWallet}, or — for free content — the most recent payout
     *       wallet the creator has used on any of their content).</li>
     *   <li>The same commission scale applies (platform / tenant / franchise),
     *       carved exactly like a purchase via {@link #buildFullSplits}.</li>
     *   <li>No duplicate-purchase blocking (tips may be repeated) and NO
     *       entitlement is granted.</li>
     *   <li>A creator cannot tip their own content.</li>
     * </ul>
     */
    public PreparePaymentResponse prepareTip(String tenantId, String userId, PrepareTipRequest request) {
        String entryId = request.entryId();
        String collectionId = request.collectionId();
        String buyerWallet = request.buyerWallet();

        boolean isCollectionTip = collectionId != null && !collectionId.isBlank();
        boolean isEntryTip = entryId != null && !entryId.isBlank();

        if (!isCollectionTip && !isEntryTip) {
            throw new IllegalArgumentException("Either entryId or collectionId is required");
        }
        if (isCollectionTip && isEntryTip) {
            throw new IllegalArgumentException("Cannot specify both entryId and collectionId");
        }

        // ── Validate and normalize the tip amount (server is the source of truth) ──
        BigDecimal amountUsd = request.amountUsd();
        if (amountUsd == null) {
            throw new IllegalArgumentException("Tip amount is required");
        }
        amountUsd = amountUsd.setScale(2, RoundingMode.HALF_UP);
        if (amountUsd.compareTo(TIP_MIN_USD) < 0 || amountUsd.compareTo(TIP_MAX_USD) > 0) {
            throw new IllegalArgumentException("TIP_AMOUNT_OUT_OF_RANGE");
        }

        // ── Resolve the tipped content + the creator's payout wallet ──
        String creatorUserId;
        String contentOwnWallet;
        if (isCollectionTip) {
            Collection collection = collectionRepository.findByTenantIdAndId(tenantId, collectionId)
                    .orElseThrow(() -> new IllegalArgumentException("Collection not found"));
            if (collection.getStatus() != CollectionStatus.PUBLISHED) {
                throw new IllegalArgumentException("Collection is not published");
            }
            creatorUserId = collection.getUserId();
            contentOwnWallet = collection.getSellerWallet();
        } else {
            Entry entry = entryRepository.findByTenantIdAndId(tenantId, entryId)
                    .orElseThrow(() -> new IllegalArgumentException("Entry not found"));
            if (entry.getStatus() != EntryStatus.PUBLISHED) {
                throw new IllegalArgumentException("Entry is not published");
            }
            creatorUserId = entry.getUserId();
            contentOwnWallet = entry.getSellerWallet();
        }

        if (userId.equals(creatorUserId)) {
            throw new IllegalArgumentException("Cannot tip your own content");
        }

        String creatorWallet = resolveCreatorTipWallet(tenantId, creatorUserId, contentOwnWallet);
        if (creatorWallet == null) {
            throw new IllegalArgumentException("CREATOR_TIPS_UNAVAILABLE");
        }
        if (creatorWallet.equals(platformConfig.getWallet())) {
            // Should never happen (the platform wallet is never a seller wallet),
            // but guard against a degenerate split where the creator == platform.
            throw new IllegalArgumentException("CREATOR_TIPS_UNAVAILABLE");
        }

        // ── USD → XLM at the locked snapshot rate ──
        var snapshot = xlmUsdPriceService.getPrice();
        BigDecimal rate = snapshot != null ? snapshot.price() : null;
        if (rate == null || rate.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalStateException("XLM/USD price unavailable — cannot process tips");
        }
        BigDecimal totalXlm = amountUsd.divide(rate, 7, RoundingMode.CEILING);
        if (totalXlm.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalStateException("Computed tip amount is non-positive");
        }
        logger.info("TIP USD→XLM conversion: ${} / {} = {} XLM",
                amountUsd.toPlainString(), rate.toPlainString(), totalXlm.toPlainString());

        // The tip target split is the creator, 100% of the non-reserved portion.
        List<PaymentSplit> targetSplits = List.of(
                new PaymentSplit(creatorWallet, SplitRole.SELLER, ONE_HUNDRED));

        // Resolve the franchise storefront, if this tip came through one (/f/<slug>).
        FranchiseReadModel franchise = null;
        String franchiseSlug = request.franchiseSlug();
        if (franchiseSlug != null && !franchiseSlug.isBlank()) {
            franchise = franchiseReadRepository
                    .findByTenantIdAndSlug(tenantId, franchiseSlug.trim().toLowerCase())
                    .filter(FranchiseReadModel::isActive)
                    .orElseThrow(() -> new IllegalArgumentException("Franchise not available"));
            if (userId.equals(franchise.getOwnerOauthUserId())) {
                throw new IllegalArgumentException("FRANCHISE_SELF_PURCHASE");
            }
        }

        // Build the full payment splits (platform + optional tenant + creator + franchise).
        List<PaymentSplit> splits = buildFullSplits(tenantId, targetSplits, franchise);

        // Re-validate every split destination is an active Stellar account before signing.
        validateSplitWalletsActive(splits, tenantId, "TIP",
                isCollectionTip ? collectionId : entryId);

        String memo = "TIP: " + formatXlmForMemo(totalXlm) + " XLM";

        StellarTransactionService.BuildResult buildResult =
                stellarTxService.buildTransaction(buyerWallet, totalXlm, splits, memo);

        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        LocalDateTime expiresAt = now.plusSeconds(stellarConfig.getTxTimeoutSeconds());

        Order order = new Order();
        order.setTenantId(tenantId);
        order.setUserId(userId);
        order.setSellerId(creatorUserId);
        order.setFranchiseId(franchise != null ? franchise.getId() : null);
        order.setAmountXlm(totalXlm);
        order.setOriginalAmountUsd(amountUsd);
        order.setXlmUsdRate(rate);
        order.setPriceCurrency("USD");
        order.setBuyerWallet(buyerWallet);
        order.setMemo(memo);
        order.setUnsignedXdr(buildResult.unsignedXdr());
        order.setIntegrityHash(buildResult.integrityHash());
        order.setStellarTxHash(buildResult.txHash());
        order.setStatus(OrderStatus.PENDING);
        order.setExpiresAt(expiresAt);
        order.setPaymentSplits(splits);
        order.setTargetType(TargetType.TIP);
        // Record the tipped content as context (never grants an entitlement).
        if (isCollectionTip) {
            order.setCollectionId(collectionId);
        } else {
            order.setEntryId(entryId);
        }

        Order saved = orderRepository.save(order);

        logger.info("Tip prepared: orderId={}, {}={}, buyer={}, amount=${}, total={} XLM",
                saved.getId(),
                isCollectionTip ? "collectionId" : "entryId",
                isCollectionTip ? collectionId : entryId,
                buyerWallet, amountUsd.toPlainString(), totalXlm.toPlainString());

        return toResponse(saved);
    }

    /**
     * Phase 1 for a Publish Priority Fee (requirement 6): validates the queue
     * item is the caller's, still QUEUED in an OPEN block, and builds the
     * unsigned tx for the exact XLM amount the user chose (> 0, cumulative).
     * Split policy: main tenant → 100% platform; secondary tenants → platform
     * fee percent + remainder to the tenant owner (same criterion as sales).
     */
    public PreparePaymentResponse preparePublishFee(String tenantId, String userId,
                                                    PreparePublishFeeRequest request) {
        var item = publishingQueueService.requireBoostableItem(tenantId, userId, request.queueItemId());

        BigDecimal amountXlm = request.amountXlm();
        if (amountXlm == null || amountXlm.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("FEE_AMOUNT_INVALID");
        }
        amountXlm = amountXlm.setScale(7, RoundingMode.DOWN);
        if (amountXlm.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("FEE_AMOUNT_INVALID");
        }

        List<PaymentSplit> splits = buildPublishingSplits(tenantId);
        validateSplitWalletsActive(splits, tenantId, "PUBLISH_FEE", request.queueItemId());

        String memo = "PUBLISH FEE: " + formatXlmForMemo(amountXlm) + " XLM";
        StellarTransactionService.BuildResult buildResult =
                stellarTxService.buildTransaction(request.buyerWallet(), amountXlm, splits, memo);

        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        Order order = new Order();
        order.setTenantId(tenantId);
        order.setUserId(userId);
        order.setAmountXlm(amountXlm);
        order.setPriceCurrency("XLM");
        order.setBuyerWallet(request.buyerWallet());
        order.setMemo(memo);
        order.setUnsignedXdr(buildResult.unsignedXdr());
        order.setIntegrityHash(buildResult.integrityHash());
        order.setStellarTxHash(buildResult.txHash());
        order.setStatus(OrderStatus.PENDING);
        order.setExpiresAt(now.plusSeconds(stellarConfig.getTxTimeoutSeconds()));
        order.setPaymentSplits(splits);
        order.setTargetType(TargetType.PUBLISH_FEE);
        order.setPublishQueueItemId(item.getId());
        order.setPublishSpaceId(item.getSpaceId());
        order.setPublishEntityType(item.getEntityType().name());
        order.setPublishEntityId(item.getEntityId());

        Order saved = orderRepository.save(order);
        logger.info("Publish fee prepared: orderId={}, itemId={}, buyer={}, amount={} XLM",
                saved.getId(), item.getId(), request.buyerWallet(), amountXlm.toPlainString());
        return toResponse(saved);
    }

    /**
     * Phase 1 for a FastPass (requirement 7): validates the entity/space and
     * that the base slots are sold out, prices the pass from the space's USD
     * config (default $2) converted at the locked XLM/USD rate, and builds
     * the unsigned tx. The queue item is created only on confirmation.
     */
    public PreparePaymentResponse prepareFastPass(String tenantId, String userId,
                                                  PrepareFastPassRequest request) {
        org.earnlumens.mediastore.domain.publishing.model.PublishingEntityType entityType;
        try {
            entityType = org.earnlumens.mediastore.domain.publishing.model.PublishingEntityType
                    .valueOf(request.entityType());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("ENTITY_TYPE_NOT_SUPPORTED");
        }
        var space = publishingQueueService.requireFastPassTarget(
                tenantId, userId, entityType, request.entityId(), request.spaceId());

        BigDecimal amountUsd = space.effectiveFastPassPriceUsd().setScale(2, RoundingMode.HALF_UP);
        var snapshot = xlmUsdPriceService.getPrice();
        BigDecimal rate = snapshot != null ? snapshot.price() : null;
        if (rate == null || rate.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalStateException("XLM/USD price unavailable — cannot process FastPass");
        }
        BigDecimal totalXlm = amountUsd.divide(rate, 7, RoundingMode.CEILING);
        if (totalXlm.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalStateException("Computed FastPass amount is non-positive");
        }

        List<PaymentSplit> splits = buildPublishingSplits(tenantId);
        validateSplitWalletsActive(splits, tenantId, "PUBLISH_FAST_PASS", request.entityId());

        String memo = "FASTPASS: " + formatXlmForMemo(totalXlm) + " XLM";
        StellarTransactionService.BuildResult buildResult =
                stellarTxService.buildTransaction(request.buyerWallet(), totalXlm, splits, memo);

        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        Order order = new Order();
        order.setTenantId(tenantId);
        order.setUserId(userId);
        order.setAmountXlm(totalXlm);
        order.setOriginalAmountUsd(amountUsd);
        order.setXlmUsdRate(rate);
        order.setPriceCurrency("USD");
        order.setBuyerWallet(request.buyerWallet());
        order.setMemo(memo);
        order.setUnsignedXdr(buildResult.unsignedXdr());
        order.setIntegrityHash(buildResult.integrityHash());
        order.setStellarTxHash(buildResult.txHash());
        order.setStatus(OrderStatus.PENDING);
        order.setExpiresAt(now.plusSeconds(stellarConfig.getTxTimeoutSeconds()));
        order.setPaymentSplits(splits);
        order.setTargetType(TargetType.PUBLISH_FAST_PASS);
        order.setPublishSpaceId(request.spaceId());
        order.setPublishEntityType(entityType.name());
        order.setPublishEntityId(request.entityId());

        Order saved = orderRepository.save(order);
        logger.info("FastPass prepared: orderId={}, spaceId={}, entity={}/{}, buyer={}, amount=${} ({} XLM)",
                saved.getId(), request.spaceId(), entityType, request.entityId(),
                request.buyerWallet(), amountUsd.toPlainString(), totalXlm.toPlainString());
        return toResponse(saved);
    }

    /**
     * Split policy for publishing payments (fees & FastPass), per product
     * decision: the MAIN tenant (earnlumens) keeps 100% for the platform;
     * SECONDARY tenants pay the platform its fee percent (default 10%) and
     * the remainder goes to the tenant owner's wallet.
     *
     * <p>H7: a secondary tenant without a payout wallet is a configuration
     * error, not a reason to route its share to the platform. The payment is
     * refused with {@code TENANT_PAYOUT_UNCONFIGURED} before any order exists.
     */
    private List<PaymentSplit> buildPublishingSplits(String tenantId) {
        BigDecimal platformPercent = platformConfig.getFeePercent();
        String platformWallet = platformConfig.getWallet();

        if (TenantResolver.DEFAULT_TENANT.equals(tenantId)) {
            return List.of(new PaymentSplit(platformWallet, SplitRole.PLATFORM, ONE_HUNDRED));
        }

        TenantReadModel t = tenantConfigService.findActiveBySubdomain(tenantId).orElse(null);
        String tenantWallet = t == null ? null : t.getTenantWallet();
        if (tenantWallet == null || tenantWallet.isBlank()) {
            logger.error("TENANT_PAYOUT_UNCONFIGURED: publishing payment on tenant {} without a payout wallet "
                    + "(tenant doc {}) — refusing instead of routing 100% to the platform",
                    tenantId, t == null ? "missing/inactive" : "present");
            throw new IllegalArgumentException(TENANT_PAYOUT_UNCONFIGURED);
        }
        if (tenantWallet.equals(platformWallet)) {
            // Platform-operated secondary tenant: nothing to split.
            return List.of(new PaymentSplit(platformWallet, SplitRole.PLATFORM, ONE_HUNDRED));
        }
        if (t.getPlatformFeePercent() != null) {
            platformPercent = t.getPlatformFeePercent();
        }
        if (platformPercent.compareTo(BigDecimal.ZERO) <= 0
                || platformPercent.compareTo(ONE_HUNDRED) >= 0) {
            platformPercent = platformConfig.getFeePercent();
        }
        BigDecimal tenantPercent = ONE_HUNDRED.subtract(platformPercent);
        List<PaymentSplit> splits = new ArrayList<>();
        splits.add(new PaymentSplit(platformWallet, SplitRole.PLATFORM, platformPercent));
        splits.add(new PaymentSplit(tenantWallet, SplitRole.TENANT, tenantPercent));
        return splits;
    }

    /**
     * Pre-sign check that every destination is an active Stellar account.
     * The tenant's payout is a <b>mandatory</b> payee (H7): when it is the
     * one that is dead the error names the operator's misconfiguration
     * ({@code TENANT_PAYOUT_UNCONFIGURED}) instead of the generic
     * {@code SPLIT_WALLET_NOT_ACTIVE}, so the storefront can tell the buyer
     * the store — not their wallet — is the problem.
     */
    private void validateSplitWalletsActive(List<PaymentSplit> splits, String tenantId,
                                            String kind, String contextId) {
        for (PaymentSplit split : splits) {
            if (!stellarTxService.isAccountActiveCached(split.getWallet())) {
                logger.error("{} split wallet not active on Stellar: role={}, wallet={}, tenant={}, context={}",
                        kind, split.getRole(), split.getWallet(), tenantId, contextId);
                if (split.getRole() == SplitRole.TENANT) {
                    throw new IllegalArgumentException(TENANT_PAYOUT_UNCONFIGURED);
                }
                throw new IllegalArgumentException("SPLIT_WALLET_NOT_ACTIVE");
            }
        }
    }

    /**
     * Formats an XLM amount for the human-readable transaction MEMO: at most 4
     * decimals (truncated, since the MEMO is purely indicative) and no trailing
     * zeros (e.g. {@code 33.1429792 -> "33.1429"}, {@code 5.00 -> "5"}). The exact
     * on-chain amount is unaffected; only the MEMO label uses this format.
     */
    private String formatXlmForMemo(BigDecimal xlm) {
        return xlm.setScale(4, RoundingMode.DOWN).stripTrailingZeros().toPlainString();
    }

    /**
     * Resolves the creator's payout wallet for a tip.
     * <ol>
     *   <li>The tipped content's own {@code sellerWallet} when present (paid content).</li>
     *   <li>Otherwise the most recent payout wallet the creator has used on any of
     *       their PUBLISHED content (covers tips on free content). Wallets were
     *       validated as active Stellar accounts when the content was published,
     *       and are re-validated before the buyer signs.</li>
     * </ol>
     * Returns {@code null} when the creator has never configured a payout wallet.
     */
    private String resolveCreatorTipWallet(String tenantId, String creatorUserId, String contentOwnWallet) {
        if (contentOwnWallet != null && !contentOwnWallet.isBlank()) {
            return contentOwnWallet;
        }

        var pageable = PageRequest.of(0, TIP_WALLET_LOOKUP_SCAN,
                Sort.by(Sort.Direction.DESC, "createdAt"));

        String fromEntries = entryRepository
                .findByTenantIdAndUserIdAndStatus(tenantId, creatorUserId, EntryStatus.PUBLISHED, pageable)
                .getContent().stream()
                .map(Entry::getSellerWallet)
                .filter(w -> w != null && !w.isBlank())
                .findFirst()
                .orElse(null);
        if (fromEntries != null) {
            return fromEntries;
        }

        return collectionRepository
                .findByTenantIdAndUserId(tenantId, creatorUserId, pageable)
                .getContent().stream()
                .filter(c -> c.getStatus() == CollectionStatus.PUBLISHED)
                .map(Collection::getSellerWallet)
                .filter(w -> w != null && !w.isBlank())
                .findFirst()
                .orElse(null);
    }

    /**
     * Process existing orders for the same buyer + target before creating a new one.

     * <ul>
     *   <li>COMPLETED — self-heals a missing entitlement (crash between completion
     *       and grant), then rejects with "Content already purchased".</li>
     *   <li>PENDING (non-expired) — reused (same XDR, no new tx).</li>
     *   <li>PROCESSING — reconciled against the chain: if the tx landed the order
     *       is completed + entitled (rejects as purchased); if the tx window is
     *       still open the prepare is blocked (a submit may be in flight — creating
     *       a new order here is the double-payment path); if the window closed
     *       without landing the order is expired and a new one is allowed.</li>
     *   <li>FAILED — reconciled against the chain: a late-landing tx is promoted to
     *       COMPLETED + entitlement (rejects as purchased); otherwise the order is
     *       recycled to EXPIRED and a new purchase may proceed.</li>
     *   <li>Stale PENDING — marked EXPIRED.</li>
     * </ul>
     */
    private Order processExistingOrders(List<Order> existingOrders) {
        Order reusableOrder = null;
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        for (Order existing : existingOrders) {
            switch (existing.getStatus()) {
                case COMPLETED -> {
                    // Self-heal: crash window between tryComplete and createEntitlement.
                    if (entitlementRepository.findOrderIdsWithEntitlements(List.of(existing.getId())).isEmpty()) {
                        logger.error("COMPLETED order without entitlement detected at prepare — self-healing: "
                                + "orderId={}, userId={}", existing.getId(), existing.getUserId());
                        createEntitlement(existing);
                    }
                    throw new IllegalStateException("Content already purchased");
                }
                case PENDING -> {
                    if (existing.getExpiresAt() != null && existing.getExpiresAt().isAfter(now)) {
                        reusableOrder = existing;
                    } else {
                        orderRepository.tryTransitionStatus(existing.getTenantId(), existing.getId(),
                                OrderStatus.PENDING, OrderStatus.EXPIRED);
                    }
                }
                case PROCESSING -> {
                    ReconcileOutcome outcome = reconcileOrder(existing);
                    if (outcome == ReconcileOutcome.COMPLETED) {
                        throw new IllegalStateException("Content already purchased");
                    }
                    if (outcome == ReconcileOutcome.IN_FLIGHT || outcome == ReconcileOutcome.CLOSING_UNAVAILABLE) {
                        // A submit may still be running (or the tx may still land
                        // within its timebounds), or the payment is confirmed but
                        // cannot be completed yet. Creating a new order now is the
                        // double-payment path — block until it resolves.
                        throw new IllegalStateException("PAYMENT_IN_PROGRESS");
                    }
                    // FINALIZED_NOT_ON_CHAIN — order expired, a new purchase may proceed.
                }
                case FAILED -> {
                    ReconcileOutcome outcome = reconcileOrder(existing);
                    if (outcome == ReconcileOutcome.COMPLETED) {
                        throw new IllegalStateException("Content already purchased");
                    }
                    if (outcome == ReconcileOutcome.CLOSING_UNAVAILABLE) {
                        // Paid on-chain, not completed yet: never recycle it into a new purchase.
                        throw new IllegalStateException("PAYMENT_IN_PROGRESS");
                    }
                    if (outcome == ReconcileOutcome.IN_FLIGHT) {
                        // Definitive Horizon rejection + not on-chain right now: allow an
                        // honest retry instead of blocking the buyer for the whole window.
                        orderRepository.tryTransitionStatus(existing.getTenantId(), existing.getId(),
                                OrderStatus.FAILED, OrderStatus.EXPIRED);
                    }
                    // FINALIZED_NOT_ON_CHAIN — already expired by reconcileOrder.
                }
                default -> { /* EXPIRED / REFUNDED — nothing to do */ }
            }
        }
        return reusableOrder;
    }

    /**
     * Result of the fast, non-blocking phase of {@code submit()}: the order is
     * atomically locked in PROCESSING and the signed XDR fully verified. The
     * remaining work (Horizon submission + on-chain confirmation) is blocking
     * and may run inline (sync mode) or on a background executor (async mode).
     */
    public record LockedSubmission(Order order, org.stellar.sdk.Transaction transaction) {}

    /**
     * Phase 2: Submit a signed transaction (full synchronous pipeline).
     *
     * Hardened pipeline:
     * <ol>
     *   <li>Atomic CAS lock PENDING → PROCESSING (ownership + tenant + expiry
     *       enforced inside the same atomic query — no race window).</li>
     *   <li>Strict verification of the client-supplied signed XDR against the
     *       persisted order: tx hash equality plus field-by-field contrast of
     *       source account, memo, native asset, destinations and amounts.</li>
     *   <li>Anti-replay: rejects any tx hash already consumed by another COMPLETED order.</li>
     *   <li>Submission to Horizon with classified outcome; ambiguous outcomes
     *       (timeouts) are resolved by querying the official Horizon
     *       GET /transactions/{hash} endpoint — never assumed.</li>
     *   <li>Order is COMPLETED only after Horizon confirms the exact tx hash
     *       on-chain as successful, via an atomic CAS PROCESSING → COMPLETED.</li>
     *   <li>Entitlement is created only from a confirmed COMPLETED order.</li>
     * </ol>
     */
    public SubmitPaymentResponse submit(String tenantId, String userId, SubmitPaymentRequest request) {
        return finalizeSubmission(lockAndVerify(tenantId, userId, request));
    }

    /**
     * Fast phase of the submit pipeline (steps 1–3): atomic PROCESSING lock,
     * strict signed-XDR verification and anti-replay. No network I/O against
     * Horizon — completes in milliseconds, never blocks the caller.
     */
    public LockedSubmission lockAndVerify(String tenantId, String userId, SubmitPaymentRequest request) {
        String orderId = request.orderId();
        String signedXdr = request.signedXdr();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

        // 1. Atomically lock the order: PENDING → PROCESSING.
        // The CAS query enforces tenant, ownership, PENDING status and non-expired
        // window in a single atomic operation, so two concurrent submits of the
        // same order can never both proceed (double-spend / double-entitlement guard).
        Order order = orderRepository.tryLockForProcessing(tenantId, orderId, userId, signedXdr, now)
                .orElseThrow(() -> explainLockFailure(tenantId, orderId, userId, now));

        // 2. Verify the signed XDR is EXACTLY the transaction this backend prepared.
        // Hash equality covers every field; explicit checks of amount, native asset,
        // destinations and memo against the DB snapshot add defense in depth.
        final org.stellar.sdk.Transaction transaction;
        try {
            transaction = stellarTxService.verifySignedXdrAgainstOrder(signedXdr, order);
        } catch (SecurityException e) {
            failOrder(tenantId, orderId);
            logger.error("Rejected tampered/mismatched signed XDR: orderId={}, userId={}: {}",
                    orderId, userId, e.getMessage());
            throw new IllegalArgumentException("Signed transaction does not match the prepared order");
        }

        String expectedTxHash = order.getStellarTxHash();

        // 3. Anti-replay: a Stellar tx hash may unlock content at most once.
        if (orderRepository.existsCompletedByStellarTxHashExcludingOrder(expectedTxHash, orderId)) {
            failOrder(tenantId, orderId);
            logger.error("Replay attempt blocked: txHash={} already consumed by another order (orderId={})",
                    expectedTxHash, orderId);
            throw new IllegalStateException("Transaction hash already used by a completed order");
        }

        return new LockedSubmission(order, transaction);
    }

    /**
     * Blocking phase of the submit pipeline (steps 4–8): Horizon submission,
     * mandatory on-chain confirmation (may poll up to ~20 s), CAS completion
     * and idempotent entitlement creation. In async mode this runs on a
     * background executor; any failure leaves the order FAILED for the
     * reconciliation watchdog to issue the final verdict against the chain.
     */
    public SubmitPaymentResponse finalizeSubmission(LockedSubmission locked) {
        Order order = locked.order();
        org.stellar.sdk.Transaction transaction = locked.transaction();
        String tenantId = order.getTenantId();
        String orderId = order.getId();
        String userId = order.getUserId();
        String expectedTxHash = order.getStellarTxHash();

        // 4. Submit to the Stellar network and resolve the real outcome.
        StellarTransactionService.SubmissionOutcome outcome = stellarTxService.submitTransaction(transaction);
        if (outcome == StellarTransactionService.SubmissionOutcome.REJECTED) {
            failOrder(tenantId, orderId);
            throw new RuntimeException("Payment failed: transaction rejected by the Stellar network");
        }

        // 5. Server-side confirmation against Horizon — the ONLY source of truth.
        // Even when Horizon's submit response claimed success, we re-verify the
        // exact tx hash on-chain (existence, successful=true, ledger inclusion,
        // source account) before releasing anything.
        boolean confirmed = confirmOnChainWithRetry(expectedTxHash, order,
                outcome == StellarTransactionService.SubmissionOutcome.UNKNOWN);
        if (!confirmed) {
            failOrder(tenantId, orderId);
            logger.error("Payment not confirmed on-chain: orderId={}, txHash={}", orderId, expectedTxHash);
            throw new RuntimeException("Payment failed: transaction could not be confirmed on the Stellar network");
        }

        // 6. Atomic CAS PROCESSING → COMPLETED. If another thread already moved
        // the state, do NOT create a second entitlement. The same write
        // enforces that the tx hash backs a single COMPLETED order: the
        // check in lockAndVerify is check-then-act, this one is not.
        final Order completed;
        try {
            completed = orderRepository.tryComplete(tenantId, orderId, expectedTxHash,
                            LocalDateTime.now(ZoneOffset.UTC))
                    .orElseThrow(() -> new IllegalStateException(
                            "Order state changed concurrently during completion (orderId=" + orderId + ")"));
        } catch (TxHashAlreadyConsumedException e) {
            failOrder(tenantId, orderId);
            logger.error("{} — replay blocked at completion: txHash={} already backs another COMPLETED "
                    + "order (orderId={})", TX_HASH_CONSUMED_MARKER, expectedTxHash, orderId);
            throw new IllegalStateException("Transaction hash already used by a completed order");
        } catch (OrderClosingUnavailableException e) {
            // Confirmed on-chain but not completable right now. The order stays
            // PROCESSING — never FAILED — and reconciliation completes it.
            logger.error("{} — payment confirmed on-chain but not completed, left to reconciliation: "
                    + "orderId={}, txHash={}: {}", CLOSING_UNAVAILABLE_MARKER, orderId, expectedTxHash,
                    e.getMessage());
            return new SubmitPaymentResponse(orderId, expectedTxHash, OrderStatus.PROCESSING.name(),
                    order.getEntryId(), order.getCollectionId());
        }

        // 7. Expire all other PENDING orders for this buyer (single atomic bulk update).
        // A successful submission changes the buyer's on-chain sequence number,
        // which invalidates the XDR in any previously prepared orders (tx_bad_seq).
        long expired = orderRepository.expirePendingOrdersForUserExcept(tenantId, userId, orderId);
        if (expired > 0) {
            logger.info("Expired {} stale PENDING orders for buyer userId={} after successful payment",
                    expired, userId);
        }

        // 8. Create entitlement from the confirmed COMPLETED order (idempotent).
        // The money is on-chain and the order is COMPLETED: a transient store
        // failure here must NOT surface as a payment error. The reconciliation
        // watchdog detects COMPLETED orders without entitlement and repairs them.
        try {
            createEntitlement(completed);
        } catch (Exception e) {
            logger.error("ENTITLEMENT_CREATION_FAILED — payment confirmed on-chain, entitlement will be "
                            + "repaired by the payment reconciliation watchdog: orderId={}, txHash={}",
                    orderId, expectedTxHash, e);
        }

        logger.info("Payment completed: orderId={}, txHash={}, entryId={}, collectionId={}",
                orderId, expectedTxHash, completed.getEntryId(), completed.getCollectionId());

        return new SubmitPaymentResponse(
                orderId,
                expectedTxHash,
                OrderStatus.COMPLETED.name(),
                completed.getEntryId(),
                completed.getCollectionId()
        );
    }

    /**
     * Read-only status of a buyer's own order — polled by the frontend while an
     * async submission is being confirmed on-chain. Ownership and tenant are
     * enforced; never leaks other users' orders.
     */
    public SubmitPaymentResponse getOrderStatus(String tenantId, String userId, String orderId) {
        Order order = orderRepository.findByTenantIdAndId(tenantId, orderId)
                .filter(o -> o.getUserId().equals(userId))
                .orElseThrow(() -> new IllegalArgumentException("Order not found"));
        return new SubmitPaymentResponse(
                order.getId(),
                order.getStellarTxHash(),
                order.getStatus().name(),
                order.getEntryId(),
                order.getCollectionId()
        );
    }

    /**
     * Confirms the tx on-chain via Horizon. When the submission outcome was
     * ambiguous (timeout), polls a few times to let the ledger close before
     * giving a final verdict. Never returns true without positive confirmation.
     */
    private boolean confirmOnChainWithRetry(String txHash, Order order, boolean ambiguousOutcome) {
        int attempts = ambiguousOutcome ? ONCHAIN_VERIFY_MAX_ATTEMPTS : ONCHAIN_VERIFY_CONFIRMED_ATTEMPTS;
        for (int i = 0; i < attempts; i++) {
            if (i > 0) {
                try {
                    Thread.sleep(ONCHAIN_VERIFY_DELAY_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            if (stellarTxService.verifyTransactionOnChain(txHash, order)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Diagnoses why the atomic PROCESSING lock could not be acquired and maps it
     * to the appropriate error. Also expires the order if its window elapsed.
     */
    private RuntimeException explainLockFailure(String tenantId, String orderId, String userId, LocalDateTime now) {
        Optional<Order> existing = orderRepository.findByTenantIdAndId(tenantId, orderId);
        if (existing.isEmpty()) {
            return new IllegalArgumentException("Order not found");
        }
        Order order = existing.get();
        if (!order.getUserId().equals(userId)) {
            return new IllegalArgumentException("Order does not belong to this user");
        }
        if (order.getStatus() == OrderStatus.PENDING
                && order.getExpiresAt() != null && !order.getExpiresAt().isAfter(now)) {
            orderRepository.tryTransitionStatus(tenantId, orderId, OrderStatus.PENDING, OrderStatus.EXPIRED);
            return new IllegalStateException("Order has expired");
        }
        return new IllegalStateException("Order is not in PENDING state (current: " + order.getStatus() + ")");
    }

    /** Atomically marks a PROCESSING order as FAILED (CAS — never downgrades COMPLETED). */
    private void failOrder(String tenantId, String orderId) {
        orderRepository.tryTransitionStatus(tenantId, orderId, OrderStatus.PROCESSING, OrderStatus.FAILED)
                .ifPresentOrElse(
                        o -> logger.info("Order marked FAILED: orderId={}", orderId),
                        () -> logger.warn("Could not mark order FAILED (state already changed): orderId={}", orderId));
    }

    /** Result of reconciling a PROCESSING/FAILED order against the chain. */
    public enum ReconcileOutcome {
        /** The tx is confirmed on-chain — order completed and entitlement ensured. */
        COMPLETED,
        /** Not on-chain (yet) and the tx window is still open — no verdict possible. */
        IN_FLIGHT,
        /** Window closed without the tx ever landing — order finalized as EXPIRED. */
        FINALIZED_NOT_ON_CHAIN,
        /**
         * Confirmed on-chain, but orders cannot be completed right now (the
         * uniqueness guarantee is not in place). The order is untouched and
         * must not be recycled: the next cycle retries.
         */
        CLOSING_UNAVAILABLE
    }

    /**
     * Reconciles an order stuck in PROCESSING (crash between Horizon submission
     * and completion) or marked FAILED prematurely (tx landed after the polling
     * window) against the chain — Horizon is the only source of truth.
     *
     * <p>Invariant restored: a payment confirmed on-chain ALWAYS ends as a
     * COMPLETED order with an ACTIVE entitlement; a tx that can no longer land
     * (timebounds + grace elapsed) finalizes the order as EXPIRED so the buyer
     * can purchase again. All transitions are CAS — safe against concurrent
     * submits and multiple watchdog instances.
     */
    public ReconcileOutcome reconcileOrder(Order order) {
        OrderStatus status = order.getStatus();
        if (status != OrderStatus.PROCESSING && status != OrderStatus.FAILED) {
            throw new IllegalArgumentException(
                    "Only PROCESSING/FAILED orders can be reconciled (orderId=" + order.getId()
                            + ", status=" + status + ")");
        }
        String tenantId = order.getTenantId();
        String orderId = order.getId();
        String txHash = order.getStellarTxHash();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

        if (txHash != null && stellarTxService.verifyTransactionOnChain(txHash, order)) {
            // Anti-replay (defense in depth): a tx hash can unlock content at most once.
            if (orderRepository.existsCompletedByStellarTxHashExcludingOrder(txHash, orderId)) {
                logger.error("Reconciliation: txHash={} already consumed by another COMPLETED order — "
                        + "expiring orderId={}", txHash, orderId);
                orderRepository.tryTransitionStatus(tenantId, orderId, status, OrderStatus.EXPIRED);
                return ReconcileOutcome.FINALIZED_NOT_ON_CHAIN;
            }
            final Optional<Order> completed;
            try {
                completed = orderRepository.tryCompleteFrom(tenantId, orderId, status, txHash, now);
            } catch (TxHashAlreadyConsumedException e) {
                // Lost the race the check above cannot see: the database refused.
                logger.error("{} — reconciliation: txHash={} already backs another COMPLETED order — "
                        + "expiring orderId={}", TX_HASH_CONSUMED_MARKER, txHash, orderId);
                orderRepository.tryTransitionStatus(tenantId, orderId, status, OrderStatus.EXPIRED);
                return ReconcileOutcome.FINALIZED_NOT_ON_CHAIN;
            } catch (OrderClosingUnavailableException e) {
                logger.error("{} — reconciliation: payment confirmed on-chain but not completed, "
                        + "will retry: orderId={}, txHash={}: {}", CLOSING_UNAVAILABLE_MARKER, orderId,
                        txHash, e.getMessage());
                return ReconcileOutcome.CLOSING_UNAVAILABLE;
            }
            if (completed.isPresent()) {
                logger.warn("Reconciliation: recovered confirmed on-chain payment — orderId={}, txHash={}, "
                        + "previousStatus={}", orderId, txHash, status);
                orderRepository.expirePendingOrdersForUserExcept(tenantId, order.getUserId(), orderId);
                ensureEntitlement(completed.get());
                return ReconcileOutcome.COMPLETED;
            }
            // CAS lost: another thread moved the order. If it is COMPLETED now,
            // make sure the entitlement exists; otherwise let the next cycle retry.
            Order current = orderRepository.findByTenantIdAndId(tenantId, orderId).orElse(null);
            if (current != null && current.getStatus() == OrderStatus.COMPLETED) {
                ensureEntitlement(current);
                return ReconcileOutcome.COMPLETED;
            }
            return ReconcileOutcome.IN_FLIGHT;
        }

        boolean windowClosed = order.getExpiresAt() == null
                || !order.getExpiresAt().plusSeconds(RECONCILE_GRACE_SECONDS).isAfter(now);
        if (!windowClosed) {
            // The tx could still make it into a ledger (timebounds open) or a
            // submit thread may still be running — no final verdict yet.
            return ReconcileOutcome.IN_FLIGHT;
        }
        // Timebounds + grace elapsed: the tx can never land. Final verdict.
        orderRepository.tryTransitionStatus(tenantId, orderId, status, OrderStatus.EXPIRED)
                .ifPresent(o -> logger.info("Reconciliation: order finalized as EXPIRED (tx never landed): "
                        + "orderId={}, txHash={}", orderId, txHash));
        return ReconcileOutcome.FINALIZED_NOT_ON_CHAIN;
    }

    /**
     * Idempotently guarantees the entitlement backing a COMPLETED order exists.
     * Used by the reconciliation watchdog and the prepare self-healing path.
     */
    public void ensureEntitlement(Order order) {
        createEntitlement(order);
    }

    /**
     * Grants the buyer's entitlement after a confirmed payment (S-06 / H11).
     * Hard precondition: the backing order MUST be COMPLETED with an on-chain tx hash.
     * One entitlement per right: a first purchase inserts it, a re-purchase
     * after a refund reactivates the same {@code REVOKED} document with the new
     * order, and a repeated call for an already {@code ACTIVE} right is a no-op
     * that preserves {@code grantedAt} (R-30). Idempotent by construction.
     */
    private void createEntitlement(Order order) {
        if (order.getStatus() != OrderStatus.COMPLETED || order.getStellarTxHash() == null) {
            throw new IllegalStateException(
                    "Refusing to create entitlement: order is not a confirmed COMPLETED payment (orderId="
                            + order.getId() + ", status=" + order.getStatus() + ")");
        }

        // Tips never grant an entitlement — they unlock nothing. The payment is
        // already settled on-chain (creator paid directly); there is nothing else
        // to do. Returning here keeps the reconciliation/watchdog paths no-ops too.
        if (order.getTargetType() == TargetType.TIP) {
            return;
        }

        // Publishing orders grant no entitlement either — their effect is applied
        // to the publishing queue instead. Both effects are idempotent, so the
        // reconciliation/watchdog paths safely re-invoke them.
        if (order.getTargetType() == TargetType.PUBLISH_FEE
                || order.getTargetType() == TargetType.PUBLISH_FAST_PASS) {
            publishingQueueService.applyPaymentEffect(order);
            return;
        }

        Entitlement entitlement = new Entitlement();
        entitlement.setTenantId(order.getTenantId());
        entitlement.setUserId(order.getUserId());
        entitlement.setTargetType(order.getTargetType() != null ? order.getTargetType() : TargetType.ENTRY);
        entitlement.setEntryId(order.getEntryId());
        entitlement.setCollectionId(order.getCollectionId());
        entitlement.setFranchiseId(order.getFranchiseId());
        entitlement.setGrantType(GrantType.PURCHASE);
        entitlement.setOrderId(order.getId());
        entitlement.setStatus(EntitlementStatus.ACTIVE);
        entitlement.setGrantedAt(LocalDateTime.now(ZoneOffset.UTC));

        EntitlementRepository.UpsertOutcome outcome = entitlementRepository.upsertPurchase(entitlement);
        switch (outcome) {
            case CREATED -> logger.info("Entitlement created: userId={}, entryId={}, collectionId={}, orderId={}",
                    order.getUserId(), order.getEntryId(), order.getCollectionId(), order.getId());
            case REACTIVATED -> logger.info("Entitlement reactivated after refund: userId={}, entryId={}, "
                    + "collectionId={}, orderId={}", order.getUserId(), order.getEntryId(),
                    order.getCollectionId(), order.getId());
            case UNCHANGED -> logger.debug("Entitlement already ACTIVE (idempotent): userId={}, orderId={}",
                    order.getUserId(), order.getId());
        }
    }

    /**
     * Builds the full payment split list combining:
     * <ul>
     *   <li>PLATFORM — EarnLumens fee. Sourced from the tenant's
     *       {@code platformFeePercent} when an ACTIVE tenant doc exists,
     *       otherwise from the global {@link PlatformConfig}.</li>
     *   <li>TENANT — optional fee for the tenant operator (only when
     *       {@code tenantFeePercent > 0} and {@code tenantWallet} is set).</li>
     *   <li>SELLER / COLLABORATOR — the entry's own splits, re-scaled so all
     *       percentages (platform + tenant + entry) sum to 100%.</li>
     * </ul>
     * If the tenant doc is missing or BLOCKED we fall back to a two-way split
     * (PLATFORM + entry) using the global config so purchases keep working.
     *
     * <p>When the sale is made through a {@code franchise} ("beta"), a FRANCHISE
     * split is carved <b>out of the tenant's own share</b> equal to
     * {@code tenantPercent * commissionPercent / 100}. The final price and every
     * other split (platform, seller, collaborators) are unchanged — only the
     * tenant's portion is divided between the tenant and its franchise. A
     * franchise therefore only earns when the tenant has a non-zero fee to
     * share.
     *
     * <p>When the sale is made through a {@code reseller} link, a RESELLER split
     * is carved <b>out of the seller's own share</b> equal to the reseller
     * commission percent of the total price. The creator voluntarily gives away
     * this cut; the final price and every other split (platform, tenant,
     * franchise) are unchanged.
     */
    private List<PaymentSplit> buildFullSplits(String tenantId, List<PaymentSplit> entrySplits,
                                               FranchiseReadModel franchise) {
        return buildFullSplits(tenantId, entrySplits, franchise, null, null);
    }

    private List<PaymentSplit> buildFullSplits(String tenantId, List<PaymentSplit> entrySplits,
                                               FranchiseReadModel franchise,
                                               ResellerAttribution reseller,
                                               OriginalAttribution original) {
        BigDecimal platformPercent = platformConfig.getFeePercent();
        String platformWallet = platformConfig.getWallet();
        BigDecimal tenantPercent = BigDecimal.ZERO;
        String tenantWallet = null;

        Optional<TenantReadModel> tenantConfig = tenantConfigService.findActiveBySubdomain(tenantId);
        if (tenantConfig.isPresent()) {
            TenantReadModel t = tenantConfig.get();
            if (t.getPlatformFeePercent() != null) {
                platformPercent = t.getPlatformFeePercent();
            }
            if (t.getTenantFeePercent() != null
                    && t.getTenantFeePercent().compareTo(BigDecimal.ZERO) > 0) {
                if (t.getTenantWallet() != null && !t.getTenantWallet().isBlank()) {
                    tenantPercent = t.getTenantFeePercent();
                    tenantWallet = t.getTenantWallet();
                } else {
                    // H7: a mandatory payee that cannot be paid stops the sale
                    // (no order, no XDR). Operator misconfiguration, not the
                    // buyer's fault — logged at ERROR so it is alerted on.
                    logger.error("TENANT_PAYOUT_UNCONFIGURED: tenant {} has tenantFeePercent={} but no wallet — "
                                    + "refusing the sale until the operator configures a payout wallet",
                            tenantId, t.getTenantFeePercent());
                    throw new IllegalArgumentException(TENANT_PAYOUT_UNCONFIGURED);
                }
            }
        }

        BigDecimal reservedPercent = platformPercent.add(tenantPercent);
        if (reservedPercent.compareTo(ONE_HUNDRED) >= 0) {
            throw new IllegalStateException(
                    "Invalid fee configuration for tenant=" + tenantId
                            + ": platform% + tenant% must be < 100 (got " + reservedPercent + ")");
        }
        BigDecimal nonReservedTotal = ONE_HUNDRED.subtract(reservedPercent);

        BigDecimal entryTotal = entrySplits.stream()
                .map(PaymentSplit::getPercent)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (entryTotal.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalStateException("Entry splits total is zero — invalid configuration");
        }

        // Carve the franchise commission out of the tenant's own share. The
        // reserved total (and therefore the seller's portion) is untouched, so
        // the final price stays constant.
        BigDecimal franchisePercent = BigDecimal.ZERO;
        String franchiseWallet = null;
        if (franchise != null
                && tenantWallet != null
                && tenantPercent.compareTo(BigDecimal.ZERO) > 0
                && franchise.getCommissionPercent() != null
                && franchise.getCommissionPercent().compareTo(BigDecimal.ZERO) > 0
                && franchise.getPayoutWallet() != null
                && !franchise.getPayoutWallet().isBlank()) {
            franchisePercent = tenantPercent
                    .multiply(franchise.getCommissionPercent())
                    .divide(ONE_HUNDRED, 2, RoundingMode.HALF_UP);
            if (franchisePercent.compareTo(tenantPercent) > 0) {
                franchisePercent = tenantPercent;
            }
            franchiseWallet = franchise.getPayoutWallet();
        }
        BigDecimal effectiveTenantPercent = tenantPercent.subtract(franchisePercent);

        List<PaymentSplit> fullSplits = new ArrayList<>();
        fullSplits.add(new PaymentSplit(platformWallet, SplitRole.PLATFORM, platformPercent));
        if (tenantWallet != null && effectiveTenantPercent.compareTo(BigDecimal.ZERO) > 0) {
            fullSplits.add(new PaymentSplit(tenantWallet, SplitRole.TENANT, effectiveTenantPercent));
        }
        if (franchiseWallet != null && franchisePercent.compareTo(BigDecimal.ZERO) > 0) {
            fullSplits.add(new PaymentSplit(franchiseWallet, SplitRole.FRANCHISE, franchisePercent));
        }

        // Carve the Original First royalty out of the SELLER's own share (the
        // non-reserved pool) FIRST — the original creator has priority over the
        // reseller by design. The reserved total (platform + tenant) is
        // untouched, so the final price stays constant. A royalty that would
        // not fit inside the seller pool is skipped so the remixer always
        // keeps a positive share.
        BigDecimal originalPercent = BigDecimal.ZERO;
        String originalWallet = null;
        if (original != null
                && original.royaltyPercent() != null
                && original.royaltyPercent().compareTo(BigDecimal.ZERO) > 0
                && original.originalWallet() != null
                && !original.originalWallet().isBlank()) {
            BigDecimal candidate = original.royaltyPercent().setScale(2, RoundingMode.HALF_UP);
            if (candidate.compareTo(nonReservedTotal) >= 0) {
                logger.warn("Original royalty {}% does not fit in the seller pool {}% for tenant={} "
                                + "— ORIGINAL split omitted, sale proceeds without royalty",
                        candidate, nonReservedTotal, tenantId);
            } else {
                originalPercent = candidate;
                originalWallet = original.originalWallet();
            }
        }
        if (originalWallet != null && originalPercent.compareTo(BigDecimal.ZERO) > 0) {
            fullSplits.add(new PaymentSplit(originalWallet, SplitRole.ORIGINAL, originalPercent));
        }

        // Carve the reseller commission out of the SELLER's own share (the
        // non-reserved pool). The reserved total (platform + tenant) is
        // untouched, so the final price stays constant — the creator simply
        // shares part of their own portion with the reseller. A reseller
        // commission that would not fit inside the remaining seller pool is
        // skipped so the seller always keeps a positive share.
        BigDecimal resellerPercent = BigDecimal.ZERO;
        String resellerWallet = null;
        if (reseller != null
                && reseller.commissionPercent() != null
                && reseller.commissionPercent().compareTo(BigDecimal.ZERO) > 0
                && reseller.resellerWallet() != null
                && !reseller.resellerWallet().isBlank()) {
            BigDecimal candidate = reseller.commissionPercent().setScale(2, RoundingMode.HALF_UP);
            if (candidate.compareTo(nonReservedTotal.subtract(originalPercent)) >= 0) {
                logger.warn("Reseller commission {}% does not fit in the seller pool {}% for tenant={} "
                                + "— RESELLER split omitted, sale proceeds without attribution",
                        candidate, nonReservedTotal.subtract(originalPercent), tenantId);
            } else {
                resellerPercent = candidate;
                resellerWallet = reseller.resellerWallet();
            }
        }
        if (resellerWallet != null && resellerPercent.compareTo(BigDecimal.ZERO) > 0) {
            fullSplits.add(new PaymentSplit(resellerWallet, SplitRole.RESELLER, resellerPercent));
        }

        // The pool the entry's own splits (SELLER/COLLABORATOR) are rescaled
        // into: the non-reserved total minus any original royalty and reseller
        // commission.
        BigDecimal sellerPoolTotal = nonReservedTotal.subtract(originalPercent).subtract(resellerPercent);

        // Rescale the entry splits (SELLER/COLLABORATOR) into the seller pool.
        // The first N-1 splits are rounded to 2 decimals (HALF_UP); the LAST
        // split receives the exact remainder so the percents always sum to
        // exactly 100.00 — independent rounding could otherwise drift by ±0.01
        // per split and silently change the total charged on-chain.
        BigDecimal assigned = BigDecimal.ZERO;
        for (int i = 0; i < entrySplits.size(); i++) {
            PaymentSplit split = entrySplits.get(i);
            BigDecimal normalizedPercent;
            if (i == entrySplits.size() - 1) {
                normalizedPercent = sellerPoolTotal.subtract(assigned);
                if (normalizedPercent.compareTo(BigDecimal.ZERO) <= 0) {
                    throw new IllegalStateException(
                            "Split normalization produced a non-positive remainder for the last split"
                                    + " — invalid split configuration");
                }
            } else {
                normalizedPercent = split.getPercent()
                        .multiply(sellerPoolTotal)
                        .divide(entryTotal, 2, RoundingMode.HALF_UP);
                assigned = assigned.add(normalizedPercent);
            }
            fullSplits.add(new PaymentSplit(split.getWallet(), split.getRole(), normalizedPercent));
        }

        return fullSplits;
    }

    /**
     * A resolved reseller attribution for a purchase: the reseller's user-id
     * (for the order audit trail), their payout wallet (a split destination),
     * and the live commission percent read from the entry.
     */
    record ResellerAttribution(String resellerUserId, String resellerWallet,
                               BigDecimal commissionPercent) {}

    /**
     * A resolved Original First royalty for a remix purchase: the original
     * creator's user-id (for the order audit trail), their payout wallet (a
     * split destination), and the live royalty percent read from the ORIGINAL
     * entry.
     */
    record OriginalAttribution(String originalUserId, String originalWallet,
                               BigDecimal royaltyPercent) {}

    /**
     * Resolves the Original First royalty for an entry purchase, or
     * {@code null} when there is none. The royalty is dropped <b>silently</b>
     * (the sale proceeds, the remixer keeps the full seller share) in every
     * unresolvable case, so stale attribution data can never block a
     * legitimate purchase:
     * <ul>
     *   <li>not an entry purchase, or the entry is not a remix;</li>
     *   <li>the original entry no longer exists (or its attribution moved);</li>
     *   <li>the original creator has no payout wallet on the original entry
     *       (e.g. free content with no wallet connected);</li>
     *   <li>the original's wallet is no longer active on Stellar.</li>
     * </ul>
     * The royalty percent is read LIVE from the original entry
     * ({@code remixRoyaltyPercent}, 5–50, default 20 — never zero), exactly
     * like the reseller commission.
     */
    private OriginalAttribution resolveOriginal(String tenantId, Entry entry) {
        if (entry == null || !entry.isRemix() || entry.getOriginalEntryId() == null) {
            return null;
        }
        var originalOpt = entryRepository.findByTenantIdAndId(tenantId, entry.getOriginalEntryId());
        if (originalOpt.isEmpty()) {
            logger.warn("Original entry not found — royalty dropped: tenant={}, remix={}, original={}",
                    tenantId, entry.getId(), entry.getOriginalEntryId());
            return null;
        }
        Entry originalEntry = originalOpt.get();
        String wallet = originalEntry.getSellerWallet();
        if (wallet == null || wallet.isBlank()) {
            logger.info("Original entry has no seller wallet — royalty dropped: tenant={}, remix={}, original={}",
                    tenantId, entry.getId(), originalEntry.getId());
            return null;
        }
        // A dead ORIGINAL destination must drop the royalty here — NOT reach
        // the pre-sign split validation, which would block the buyer's
        // legitimate purchase over a third party's stale wallet.
        if (!stellarTxService.isAccountActiveCached(wallet)) {
            logger.warn("Original wallet no longer active — royalty dropped: tenant={}, remix={}, original={}",
                    tenantId, entry.getId(), originalEntry.getId());
            return null;
        }
        BigDecimal royalty = originalEntry.getRemixRoyaltyPercent() != null
                ? originalEntry.getRemixRoyaltyPercent() : new BigDecimal("20");
        return new OriginalAttribution(originalEntry.getUserId(), wallet, royalty);
    }

    /**
     * Resolves the reseller attribution for an entry purchase, or {@code null}
     * when there is none. Attribution is dropped <b>silently</b> (the sale
     * proceeds at the normal price, with no reseller split) in every ambiguous
     * or abusive case, so a bad link can never block a legitimate purchase:
     * <ul>
     *   <li>no code, or this is not an entry purchase;</li>
     *   <li>the code does not resolve to a link under this tenant;</li>
     *   <li>the link points at a different entry than the one being bought;</li>
     *   <li>the creator has disabled resells (or the entry is now free);</li>
     *   <li>the buyer is the reseller — same user-id OR same wallet — which
     *       would be a self-referral / hidden self-cashback.</li>
     * </ul>
     */
    private ResellerAttribution resolveReseller(String tenantId, String buyerUserId, String buyerWallet,
                                                Entry entry, String resellerCode) {
        if (resellerCode == null || resellerCode.isBlank() || entry == null) {
            return null;
        }
        if (!entry.isPaid() || !entry.isResellerEnabled()) {
            return null;
        }
        var linkOpt = resellerLinkRepository.findByTenantIdAndCode(tenantId, resellerCode.trim());
        if (linkOpt.isEmpty()) {
            return null;
        }
        var link = linkOpt.get();
        // The code must belong to exactly the entry being purchased.
        if (!entry.getId().equals(link.getEntryId())) {
            logger.warn("Reseller code entry mismatch: tenant={}, code=***, linkEntry={}, buyEntry={}",
                    tenantId, link.getEntryId(), entry.getId());
            return null;
        }
        // Anti-abuse: a reseller cannot earn a commission on their own purchase,
        // whether identified by user-id or by reusing the reseller payout wallet.
        boolean selfByUser = buyerUserId != null && buyerUserId.equals(link.getResellerUserId());
        boolean selfByWallet = buyerWallet != null && buyerWallet.equals(link.getResellerWallet());
        if (selfByUser || selfByWallet) {
            logger.warn("Reseller self-referral blocked: tenant={}, entry={}, byUser={}, byWallet={}",
                    tenantId, entry.getId(), selfByUser, selfByWallet);
            return null;
        }
        // The reseller wallet was verified active at link creation, but accounts
        // can be merged/removed afterwards. A dead RESELLER destination must
        // drop the attribution here — NOT reach the pre-sign split validation,
        // which would block the buyer's legitimate purchase with
        // SPLIT_WALLET_NOT_ACTIVE over a third party's stale wallet.
        if (!stellarTxService.isAccountActiveCached(link.getResellerWallet())) {
            logger.warn("Reseller wallet no longer active — attribution dropped: tenant={}, entry={}, linkId={}",
                    tenantId, entry.getId(), link.getId());
            return null;
        }
        return new ResellerAttribution(
                link.getResellerUserId(), link.getResellerWallet(), entry.getResellerCommissionPercent());
    }

    private PreparePaymentResponse toResponse(Order order) {
        String expiresAtIso = order.getExpiresAt() != null
                ? order.getExpiresAt().atOffset(ZoneOffset.UTC).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                : null;

        return new PreparePaymentResponse(
                order.getId(),
                order.getUnsignedXdr(),
                order.getIntegrityHash(),
                order.getAmountXlm(),
                order.getOriginalAmountUsd(),
                order.getPriceCurrency(),
                order.getXlmUsdRate(),
                order.getMemo(),
                expiresAtIso,
                stellarConfig.getNetworkPassphrase()
        );
    }
}
