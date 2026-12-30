package org.earnlumens.mediastore.infrastructure.persistence.media.entity;

import jakarta.validation.constraints.NotBlank;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.mapping.Document;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Document(collection = "orders")
// All indexes below are created by CoreIndexMigration (auto-index-creation is
// disabled). The two per-target indexes are deliberately NON-unique: a user may
// hold several orders for one target (FAILED/EXPIRED retries, repeated tips);
// purchase idempotency is the CAS on status, not an index.
@CompoundIndex(name = "idx_order_tenant_user_target_entry", def = "{'tenantId': 1, 'userId': 1, 'targetType': 1, 'entryId': 1}")
@CompoundIndex(name = "idx_order_tenant_user_target_coll", def = "{'tenantId': 1, 'userId': 1, 'targetType': 1, 'collectionId': 1}")
@CompoundIndex(name = "idx_order_tenant_entry_status", def = "{'tenantId': 1, 'entryId': 1, 'status': 1}")
@CompoundIndex(name = "idx_order_tenant_coll_status", def = "{'tenantId': 1, 'collectionId': 1, 'status': 1}")
@CompoundIndex(name = "idx_order_tenant_user_status_created", def = "{'tenantId': 1, 'userId': 1, 'status': 1, 'createdAt': -1}")
@CompoundIndex(name = "idx_order_tenant_seller_status_created", def = "{'tenantId': 1, 'sellerId': 1, 'status': 1, 'createdAt': -1}")
@CompoundIndex(name = "idx_order_tenant_franchise_status_created", def = "{'tenantId': 1, 'franchiseId': 1, 'status': 1, 'createdAt': -1}")
@CompoundIndex(name = "idx_order_stellar_tx", def = "{'stellarTxHash': 1}")
@CompoundIndex(name = "idx_order_status_expires", def = "{'status': 1, 'expiresAt': 1}")
public class OrderEntity {

    @Id
    private String id;

    @NotBlank
    private String tenantId;

    @NotBlank
    private String userId;

    @NotBlank
    private String targetType;

    private String entryId;

    private String collectionId;

    @NotBlank
    private String sellerId;

    /** Franchise ("beta") this sale was made through, or null for a direct tenant sale. */
    private String franchiseId;

    /** OAuth user-id of the reseller this sale is attributed to, or null. */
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

    @NotBlank
    private String status;

    private String stellarTxHash;

    @CreatedDate
    private LocalDateTime createdAt;

    private LocalDateTime completedAt;

    // ── Payment flow fields ──
    private String buyerWallet;
    private String memo;
    private String unsignedXdr;
    private String signedXdr;
    private String integrityHash;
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

    /** When the effect of a publishing payment was applied; null while it is owed. */
    private LocalDateTime deliveredAt;
    private List<PaymentSplitEntity> paymentSplits = new ArrayList<>();

    // ── Publishing Block fields (PUBLISH_FEE / PUBLISH_FAST_PASS orders) ──
    private String publishQueueItemId;
    private String publishSpaceId;
    private String publishEntityType;
    private String publishEntityId;

    public OrderEntity() {}

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getTenantId() { return tenantId; }
    public void setTenantId(String tenantId) { this.tenantId = tenantId; }

    public String getUserId() { return userId; }
    public void setUserId(String userId) { this.userId = userId; }

    public String getTargetType() { return targetType; }
    public void setTargetType(String targetType) { this.targetType = targetType; }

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

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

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

    public List<PaymentSplitEntity> getPaymentSplits() { return paymentSplits; }
    public void setPaymentSplits(List<PaymentSplitEntity> paymentSplits) { this.paymentSplits = paymentSplits; }

    public String getPublishQueueItemId() { return publishQueueItemId; }
    public void setPublishQueueItemId(String publishQueueItemId) { this.publishQueueItemId = publishQueueItemId; }
    public String getPublishSpaceId() { return publishSpaceId; }
    public void setPublishSpaceId(String publishSpaceId) { this.publishSpaceId = publishSpaceId; }
    public String getPublishEntityType() { return publishEntityType; }
    public void setPublishEntityType(String publishEntityType) { this.publishEntityType = publishEntityType; }
    public String getPublishEntityId() { return publishEntityId; }
    public void setPublishEntityId(String publishEntityId) { this.publishEntityId = publishEntityId; }
}
