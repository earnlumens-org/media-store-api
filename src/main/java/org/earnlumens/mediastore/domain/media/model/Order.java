package org.earnlumens.mediastore.domain.media.model;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

public class Order {

    private String id;
    private String tenantId;
    private String userId;
    private TargetType targetType;
    private String entryId;
    private String collectionId;
    private String sellerId;
    /** Franchise ("beta") this sale was made through, or null for a direct tenant sale. */
    private String franchiseId;
    /** OAuth user-id of the reseller this sale is attributed to, or null. Audit trail for anti-abuse. */
    private String resellerId;
    /** OAuth user id of the ORIGINAL creator paid a remix royalty on this order. Null when none. */
    private String originalCreatorId;
    private BigDecimal amountXlm;
    /** Original USD amount (only set for USD-priced entries) */
    private BigDecimal originalAmountUsd;
    /** XLM/USD rate used for conversion (only set for USD-priced entries) */
    private BigDecimal xlmUsdRate;
    /** Price currency of the entry at order time: "XLM" or "USD" */
    private String priceCurrency;
    private OrderStatus status;
    private String stellarTxHash;
    private LocalDateTime createdAt;
    private LocalDateTime completedAt;

    // ── Payment flow fields ──
    /** Buyer's Stellar public key (G...) */
    private String buyerWallet;
    /** MEMO text attached to the Stellar tx (e.g. "TOTAL: 5.00 XLM") */
    private String memo;
    /** Base-64 XDR of the unsigned transaction envelope, built by the backend */
    private String unsignedXdr;
    /** Base-64 XDR of the signed transaction envelope, returned after user signs */
    private String signedXdr;
    /** SHA-256 hex of the unsigned XDR — used to verify the user didn't tamper with the tx */
    private String integrityHash;
    /** When this order expires (timeBounds maxTime) */
    private LocalDateTime expiresAt;
    /** When the chain first proved that this order was not paid. Null while that is not established. */
    private LocalDateTime chainVerdictAt;
    /**
     * Next check against the chain. On an order without a verdict, null means not
     * scheduled yet; on one with a verdict, that the verdict is final.
     */
    private LocalDateTime nextReconcileAt;
    /**
     * Payments that may be repeated only: whether the buyer knows this one went
     * through. Null: not known. False: they tried again while it was in doubt, so
     * they must be told before being charged again.
     */
    private Boolean buyerInformed;
    /** When the effect of a publishing payment was applied; null while it is owed. Unused by the other types. */
    private LocalDateTime deliveredAt;
    /** Snapshot of the payment splits at order-creation time (amounts, not just percents) */
    private List<PaymentSplit> paymentSplits = new ArrayList<>();

    // ── Publishing Block fields (PUBLISH_FEE / PUBLISH_FAST_PASS orders) ──
    /** Queue item the priority fee applies to (PUBLISH_FEE). */
    private String publishQueueItemId;
    /** Target space (PUBLISH_FAST_PASS; denormalized context on PUBLISH_FEE). */
    private String publishSpaceId;
    /** Entity type name being published (e.g. "ENTRY"). */
    private String publishEntityType;
    /** Entity id being published. */
    private String publishEntityId;

    public Order() {}

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getTenantId() { return tenantId; }
    public void setTenantId(String tenantId) { this.tenantId = tenantId; }
    public String getUserId() { return userId; }
    public void setUserId(String userId) { this.userId = userId; }
    public TargetType getTargetType() { return targetType; }
    public void setTargetType(TargetType targetType) { this.targetType = targetType; }
    public String getEntryId() { return entryId; }
    public void setEntryId(String entryId) { this.entryId = entryId; }
    public String getCollectionId() { return collectionId; }
    public void setCollectionId(String collectionId) { this.collectionId = collectionId; }
    public String getSellerId() { return sellerId; }
    public void setSellerId(String sellerId) { this.sellerId = sellerId; }
    public String getFranchiseId() { return franchiseId; }
    public void setFranchiseId(String franchiseId) { this.franchiseId = franchiseId; }
    public String getResellerId() { return resellerId; }
    public void setResellerId(String resellerId) { this.resellerId = resellerId; }

    public String getOriginalCreatorId() { return originalCreatorId; }
    public void setOriginalCreatorId(String originalCreatorId) { this.originalCreatorId = originalCreatorId; }
    public BigDecimal getAmountXlm() { return amountXlm; }
    public void setAmountXlm(BigDecimal amountXlm) { this.amountXlm = amountXlm; }
    public BigDecimal getOriginalAmountUsd() { return originalAmountUsd; }
    public void setOriginalAmountUsd(BigDecimal originalAmountUsd) { this.originalAmountUsd = originalAmountUsd; }
    public BigDecimal getXlmUsdRate() { return xlmUsdRate; }
    public void setXlmUsdRate(BigDecimal xlmUsdRate) { this.xlmUsdRate = xlmUsdRate; }
    public String getPriceCurrency() { return priceCurrency; }
    public void setPriceCurrency(String priceCurrency) { this.priceCurrency = priceCurrency; }
    public OrderStatus getStatus() { return status; }
    public void setStatus(OrderStatus status) { this.status = status; }
    public String getStellarTxHash() { return stellarTxHash; }
    public void setStellarTxHash(String stellarTxHash) { this.stellarTxHash = stellarTxHash; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getCompletedAt() { return completedAt; }
    public void setCompletedAt(LocalDateTime completedAt) { this.completedAt = completedAt; }

    public String getBuyerWallet() { return buyerWallet; }
    public void setBuyerWallet(String buyerWallet) { this.buyerWallet = buyerWallet; }
    public String getMemo() { return memo; }
    public void setMemo(String memo) { this.memo = memo; }
    public String getUnsignedXdr() { return unsignedXdr; }
    public void setUnsignedXdr(String unsignedXdr) { this.unsignedXdr = unsignedXdr; }
    public String getSignedXdr() { return signedXdr; }
    public void setSignedXdr(String signedXdr) { this.signedXdr = signedXdr; }
    public String getIntegrityHash() { return integrityHash; }
    public void setIntegrityHash(String integrityHash) { this.integrityHash = integrityHash; }
    public LocalDateTime getExpiresAt() { return expiresAt; }
    public void setExpiresAt(LocalDateTime expiresAt) { this.expiresAt = expiresAt; }
    public LocalDateTime getChainVerdictAt() { return chainVerdictAt; }
    public void setChainVerdictAt(LocalDateTime chainVerdictAt) { this.chainVerdictAt = chainVerdictAt; }
    public LocalDateTime getNextReconcileAt() { return nextReconcileAt; }
    public void setNextReconcileAt(LocalDateTime nextReconcileAt) { this.nextReconcileAt = nextReconcileAt; }
    public Boolean getBuyerInformed() { return buyerInformed; }
    public void setBuyerInformed(Boolean buyerInformed) { this.buyerInformed = buyerInformed; }

    public LocalDateTime getDeliveredAt() { return deliveredAt; }
    public void setDeliveredAt(LocalDateTime deliveredAt) { this.deliveredAt = deliveredAt; }
    public List<PaymentSplit> getPaymentSplits() { return paymentSplits; }
    public void setPaymentSplits(List<PaymentSplit> paymentSplits) { this.paymentSplits = paymentSplits; }

    public String getPublishQueueItemId() { return publishQueueItemId; }
    public void setPublishQueueItemId(String publishQueueItemId) { this.publishQueueItemId = publishQueueItemId; }
    public String getPublishSpaceId() { return publishSpaceId; }
    public void setPublishSpaceId(String publishSpaceId) { this.publishSpaceId = publishSpaceId; }
    public String getPublishEntityType() { return publishEntityType; }
    public void setPublishEntityType(String publishEntityType) { this.publishEntityType = publishEntityType; }
    public String getPublishEntityId() { return publishEntityId; }
    public void setPublishEntityId(String publishEntityId) { this.publishEntityId = publishEntityId; }
}
