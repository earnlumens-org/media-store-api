package org.earnlumens.mediastore.application.media;

import org.earnlumens.mediastore.domain.media.dto.request.CreateCollectionRequest;
import org.earnlumens.mediastore.domain.media.dto.request.UpdateCollectionRequest;
import org.earnlumens.mediastore.domain.media.dto.response.CollectionDetailResponse;
import org.earnlumens.mediastore.domain.media.dto.response.CollectionPageResponse;
import org.earnlumens.mediastore.domain.media.dto.response.CollectionResponse;
import org.earnlumens.mediastore.domain.media.model.Collection;
import org.earnlumens.mediastore.domain.media.model.CollectionItem;
import org.earnlumens.mediastore.domain.media.model.CollectionStatus;
import org.earnlumens.mediastore.domain.media.model.CollectionType;
import org.earnlumens.mediastore.domain.media.model.EntitlementStatus;
import org.earnlumens.mediastore.domain.media.model.Entry;
import org.earnlumens.mediastore.domain.media.model.EntryStatus;
import org.earnlumens.mediastore.domain.media.model.EntryType;
import org.earnlumens.mediastore.domain.media.model.MediaVisibility;
import org.earnlumens.mediastore.domain.media.model.ModerationJob;
import org.earnlumens.mediastore.domain.media.model.ModerationJobStatus;
import org.earnlumens.mediastore.domain.media.model.PriceCurrency;
import org.earnlumens.mediastore.domain.media.model.PaymentSplit;
import org.earnlumens.mediastore.domain.media.model.SplitRole;
import org.earnlumens.mediastore.domain.media.repository.CollectionRepository;
import org.earnlumens.mediastore.domain.media.repository.EntitlementRepository;
import org.earnlumens.mediastore.domain.media.repository.EntryRepository;
import org.earnlumens.mediastore.domain.user.repository.UserRepository;
import org.earnlumens.mediastore.application.user.UserBadgeService;
import org.earnlumens.mediastore.infrastructure.r2.R2PresignedUrlService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.regex.Pattern;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class CollectionService {

    private static final Logger logger = LoggerFactory.getLogger(CollectionService.class);
    private static final DateTimeFormatter ISO_FORMATTER = DateTimeFormatter.ISO_LOCAL_DATE_TIME;
    private static final Pattern STELLAR_PUBLIC_KEY = Pattern.compile("^G[A-Z2-7]{55}$");

    private final CollectionRepository collectionRepository;
    private final EntryRepository entryRepository;
    private final EntitlementRepository entitlementRepository;
    private final UserRepository userRepository;
    private final R2PresignedUrlService r2PresignedUrlService;
    private final UserBadgeService userBadgeService;
    private final ModerationJobService moderationJobService;
    private final org.earnlumens.mediastore.application.payment.StellarTransactionService stellarTransactionService;
    private final ContentAccessPolicy accessPolicy;

    public CollectionService(CollectionRepository collectionRepository,
                             EntryRepository entryRepository,
                             EntitlementRepository entitlementRepository,
                             UserRepository userRepository,
                             R2PresignedUrlService r2PresignedUrlService,
                             UserBadgeService userBadgeService,
                             ModerationJobService moderationJobService,
                             org.earnlumens.mediastore.application.payment.StellarTransactionService stellarTransactionService,
                             ContentAccessPolicy accessPolicy) {
        this.collectionRepository = collectionRepository;
        this.entryRepository = entryRepository;
        this.entitlementRepository = entitlementRepository;
        this.userRepository = userRepository;
        this.r2PresignedUrlService = r2PresignedUrlService;
        this.userBadgeService = userBadgeService;
        this.moderationJobService = moderationJobService;
        this.stellarTransactionService = stellarTransactionService;
        this.accessPolicy = accessPolicy;
    }

    // ── CRUD ──

    public CollectionResponse createCollection(String tenantId, String userId,
                                                CreateCollectionRequest request) {
        Collection collection = new Collection();
        collection.setTenantId(tenantId);
        collection.setUserId(userId);
        collection.setTitle(request.title());
        collection.setDescription(request.description());
        collection.setCollectionType(CollectionType.valueOf(request.collectionType().toUpperCase()));
        collection.setStatus(CollectionStatus.DRAFT);
        collection.setVisibility(request.visibility() != null
                ? MediaVisibility.valueOf(request.visibility().toUpperCase())
                : MediaVisibility.PUBLIC);
        collection.setPaid(Boolean.TRUE.equals(request.isPaid()));
        collection.setPriceXlm(request.priceXlm());
        collection.setPriceUsd(request.priceUsd());
        collection.setPriceCurrency(request.priceCurrency() != null
                ? PriceCurrency.valueOf(request.priceCurrency().toUpperCase())
                : null);
        collection.setSellerWallet(request.sellerWallet());
        collection.setContentLanguage(request.contentLanguage());

        if (collection.isPaid() && (collection.getSellerWallet() == null || collection.getSellerWallet().isBlank())) {
            throw new IllegalArgumentException("sellerWallet is required for paid collections");
        }

        // Build seller payment splits for paid collections
        if (collection.isPaid()) {
            validatePaidCollectionPrice(collection);
            // The seller wallet becomes a payment-split destination; it must
            // already exist on the Stellar network or every future sale of
            // this collection would fail with op_no_destination.
            if (!stellarTransactionService.isAccountActive(collection.getSellerWallet())) {
                throw new IllegalArgumentException("WALLET_NOT_ACTIVATED");
            }
            collection.setPaymentSplits(List.of(
                    new PaymentSplit(collection.getSellerWallet(), SplitRole.SELLER, new BigDecimal("100.00"))
            ));
        }

        // Denormalize author info for fast reads
        // NOTE: this is a snapshot — kept fresh on profile change by
        // AuthService.generateTempUUID() (CollectionRepository.updateAuthorInfoByUserId).
        userRepository.findByOauthUserId(userId).ifPresent(user -> {
            collection.setAuthorUsername(user.getUsername());
            collection.setAuthorAvatarUrl(user.getProfileImageUrl());
        });

        Collection saved = collectionRepository.save(collection);
        logger.info("Created collection id={} for userId={}", saved.getId(), userId);
        return toResponse(saved, false, false);
    }

    public boolean updateCollection(String tenantId, String userId, String collectionId,
                                     UpdateCollectionRequest request) {
        Optional<Collection> opt = collectionRepository.findByTenantIdAndId(tenantId, collectionId);
        if (opt.isEmpty() || !opt.get().getUserId().equals(userId)) {
            return false;
        }

        Collection collection = opt.get();

        if (request.title() != null) collection.setTitle(request.title());
        if (request.description() != null) collection.setDescription(request.description());
        if (request.visibility() != null) {
            collection.setVisibility(MediaVisibility.valueOf(request.visibility().toUpperCase()));
        }
        if (request.isPaid() != null) collection.setPaid(request.isPaid());
        if (request.priceXlm() != null) collection.setPriceXlm(request.priceXlm());
        if (request.priceUsd() != null) collection.setPriceUsd(request.priceUsd());
        if (request.priceCurrency() != null) {
            collection.setPriceCurrency(PriceCurrency.valueOf(request.priceCurrency().toUpperCase()));
        }
        if (request.sellerWallet() != null) {
            // Blank or malformed keys must never overwrite a valid wallet: the
            // downstream isAccountActive check fails OPEN on SDK parse errors,
            // so a malformed key would otherwise slip through.
            if (!STELLAR_PUBLIC_KEY.matcher(request.sellerWallet()).matches()) {
                throw new IllegalArgumentException("Invalid Stellar public key");
            }
            collection.setSellerWallet(request.sellerWallet());
        }
        // contentLanguage is intentionally NOT user-editable here.
        // Initial value comes from creation (user-declared default) and is
        // overridden later by the moderation pipeline (source of truth).

        // Rebuild payment splits when paid status or wallet changes
        if (collection.isPaid() && collection.getSellerWallet() != null && !collection.getSellerWallet().isBlank()) {
            // Re-validate activation only when the wallet itself was changed
            // in this request; an already-stored wallet was validated before.
            if (request.sellerWallet() != null
                    && !stellarTransactionService.isAccountActive(collection.getSellerWallet())) {
                throw new IllegalArgumentException("WALLET_NOT_ACTIVATED");
            }
            collection.setPaymentSplits(List.of(
                    new PaymentSplit(collection.getSellerWallet(), SplitRole.SELLER, new BigDecimal("100.00"))
            ));
        } else if (!collection.isPaid()) {
            collection.setPaymentSplits(List.of());
        }

        // A paid collection must never be persisted in an unsellable state.
        if (collection.isPaid()) {
            if (collection.getSellerWallet() == null || collection.getSellerWallet().isBlank()) {
                throw new IllegalArgumentException("sellerWallet is required for paid collections");
            }
            validatePaidCollectionPrice(collection);
        }

        collectionRepository.save(collection);
        return true;
    }

    /**
     * A paid collection must have a positive price in its declared currency,
     * otherwise it would be publishable but unsellable (payment prepare
     * rejects it with "no valid price").
     */
    private void validatePaidCollectionPrice(Collection collection) {
        if (collection.getPriceCurrency() == PriceCurrency.USD) {
            if (collection.getPriceUsd() == null || collection.getPriceUsd().compareTo(BigDecimal.ZERO) <= 0) {
                throw new IllegalArgumentException("Price must be greater than 0 for paid collections");
            }
        } else if (collection.getPriceXlm() == null || collection.getPriceXlm().compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Price must be greater than 0 for paid collections");
        }
    }

    public boolean publishCollection(String tenantId, String userId, String collectionId) {
        Optional<Collection> opt = collectionRepository.findByTenantIdAndId(tenantId, collectionId);
        if (opt.isEmpty() || !opt.get().getUserId().equals(userId)) {
            return false;
        }

        Collection collection = opt.get();
        if (collection.getStatus() != CollectionStatus.DRAFT
                && collection.getStatus() != CollectionStatus.ARCHIVED
                && collection.getStatus() != CollectionStatus.DELETED
                && collection.getStatus() != CollectionStatus.REJECTED) {
            throw new IllegalArgumentException("Only DRAFT, ARCHIVED, DELETED or REJECTED collections can be published");
        }

        if (collection.isPaid() && (collection.getSellerWallet() == null || collection.getSellerWallet().isBlank())) {
            throw new IllegalArgumentException("sellerWallet is required for paid collections");
        }
        if (collection.isPaid()) {
            validatePaidCollectionPrice(collection);
        }

        // Validate all active items reference published entries
        List<String> itemEntryIds = collection.activeItems().stream()
                .map(CollectionItem::getEntryId).toList();
        if (!itemEntryIds.isEmpty()) {
            List<Entry> entries = entryRepository.findByTenantIdAndIdIn(tenantId, itemEntryIds);
            // Items stored before addItem checked ownership: a collection
            // holding another creator's entry is not sent to review.
            boolean foreign = entries.stream().anyMatch(e -> !collection.getUserId().equals(e.getUserId()));
            if (foreign) {
                logger.warn("publishCollection: collection {} of user {} holds entries of another creator",
                        collectionId, userId);
                throw new IllegalArgumentException("COLLECTION_HAS_FOREIGN_ENTRIES");
            }
            List<String> nonPublished = entries.stream()
                    .filter(e -> e.getStatus() != EntryStatus.PUBLISHED)
                    .map(Entry::getId).toList();
            if (!nonPublished.isEmpty()) {
                throw new IllegalArgumentException(
                        "All entries must be PUBLISHED before publishing the collection. Non-published: " + nonPublished);
            }
        }

        // Stamp the author's active badge on the collection
        userBadgeService.getActiveBadgeKey(tenantId, collection.getUserId())
                .ifPresent(collection::setAuthorBadge);

        // Send to moderation instead of publishing directly
        collection.setStatus(CollectionStatus.IN_REVIEW);
        collection.setModerationFeedback(null);
        collectionRepository.save(collection);

        createCollectionModerationJob(tenantId, collection);

        logger.info("Collection id={} submitted for moderation (IN_REVIEW)", collectionId);
        return true;
    }

    private void createCollectionModerationJob(String tenantId, Collection collection) {
        // Skip if there's already an active moderation job for this collection
        if (moderationJobService.findActiveByTenantIdAndEntryId(tenantId, collection.getId()).isPresent()) {
            logger.debug("createCollectionModerationJob: skipping — active job exists for collection={}",
                    collection.getId());
            return;
        }

        ModerationJob job = new ModerationJob();
        job.setTenantId(tenantId);
        job.setEntryId(collection.getId());
        job.setSourceR2Key("");
        job.setThumbnailR2Key(collection.getCoverR2Key());
        job.setEntryType(EntryType.COLLECTION);
        job.setEntryTitle(collection.getTitle());
        job.setEntryDescription(collection.getDescription());
        job.setStatus(ModerationJobStatus.PENDING);
        job.setRetryCount(0);
        job.setMaxRetries(moderationJobService.getMaxRetries());
        moderationJobService.createJob(job);

        logger.info("createCollectionModerationJob: created moderation job for collection={}",
                collection.getId());
    }

    public boolean archiveCollection(String tenantId, String userId, String collectionId) {
        Optional<Collection> opt = collectionRepository.findByTenantIdAndId(tenantId, collectionId);
        if (opt.isEmpty() || !opt.get().getUserId().equals(userId)) {
            return false;
        }

        Collection collection = opt.get();
        collection.setStatus(CollectionStatus.ARCHIVED);
        collectionRepository.save(collection);
        logger.info("Archived collection id={}", collectionId);
        return true;
    }

    public boolean unarchiveCollection(String tenantId, String userId, String collectionId) {
        Optional<Collection> opt = collectionRepository.findByTenantIdAndId(tenantId, collectionId);
        if (opt.isEmpty() || !opt.get().getUserId().equals(userId)) {
            return false;
        }

        Collection collection = opt.get();
        if (collection.getStatus() != CollectionStatus.ARCHIVED) {
            throw new IllegalArgumentException("Only ARCHIVED collections can be unarchived");
        }

        collection.setStatus(CollectionStatus.DRAFT);
        collectionRepository.save(collection);
        logger.info("Unarchived collection id={}", collectionId);
        return true;
    }

    /**
     * Soft-delete a collection: same access rules as ARCHIVED (prior buyers keep access)
     * but tracked as a separate user-facing bucket. Reversible via
     * {@link #restoreDeletedCollection}.
     */
    public boolean softDeleteCollection(String tenantId, String userId, String collectionId) {
        Optional<Collection> opt = collectionRepository.findByTenantIdAndId(tenantId, collectionId);
        if (opt.isEmpty() || !opt.get().getUserId().equals(userId)) {
            return false;
        }

        Collection collection = opt.get();
        collection.setStatus(CollectionStatus.DELETED);
        collectionRepository.save(collection);
        logger.info("Soft-deleted collection id={}", collectionId);
        return true;
    }

    public boolean restoreDeletedCollection(String tenantId, String userId, String collectionId) {
        Optional<Collection> opt = collectionRepository.findByTenantIdAndId(tenantId, collectionId);
        if (opt.isEmpty() || !opt.get().getUserId().equals(userId)) {
            return false;
        }

        Collection collection = opt.get();
        if (collection.getStatus() != CollectionStatus.DELETED) {
            throw new IllegalArgumentException("Only DELETED collections can be restored");
        }

        collection.setStatus(CollectionStatus.DRAFT);
        collectionRepository.save(collection);
        logger.info("Restored soft-deleted collection id={}", collectionId);
        return true;
    }

    /** Error code of the 409 returned when a collection with buyers is hard-deleted (H2). */
    public static final String COLLECTION_HAS_BUYERS = "COLLECTION_HAS_BUYERS";

    public boolean deleteCollection(String tenantId, String userId, String collectionId) {
        Optional<Collection> opt = collectionRepository.findByTenantIdAndId(tenantId, collectionId);
        if (opt.isEmpty() || !opt.get().getUserId().equals(userId)) {
            return false;
        }

        Collection collection = opt.get();
        if (collection.getStatus() != CollectionStatus.DRAFT
                && collection.getStatus() != CollectionStatus.REJECTED) {
            throw new IllegalArgumentException("Only DRAFT or REJECTED collections can be deleted");
        }
        // A collection somebody paid for is never hard-deleted: the entitlement
        // would point at nothing (H2 action 3). Soft delete remains available.
        if (entitlementRepository.existsByTenantIdAndCollectionId(tenantId, collectionId)) {
            throw new IllegalStateException(COLLECTION_HAS_BUYERS);
        }

        collectionRepository.deleteByTenantIdAndId(tenantId, collectionId);
        logger.info("Deleted collection id={}", collectionId);
        return true;
    }

    // ── Item Management ──
    // Membership records are never deleted (H2 / D-20 / S-04): adding appends
    // {entryId, position, addedAt}; removing stamps removedAt and clears the
    // position; reordering touches active records only. Nothing here writes
    // an entitlement — the buyer's right is evaluated from these dates.

    public boolean addItem(String tenantId, String userId, String collectionId, String entryId) {
        Optional<Collection> opt = collectionRepository.findByTenantIdAndId(tenantId, collectionId);
        if (opt.isEmpty() || !opt.get().getUserId().equals(userId)) {
            return false;
        }

        // Verify the entry exists, belongs to the collection's creator and is
        // published. A collection is sold by its creator and releases every
        // entry it holds, so it only takes that creator's own entries
        // (EL-MT-005). Another creator's entry is answered exactly like a
        // missing one: nothing about it is disclosed.
        Entry entry = entryRepository.findByTenantIdAndId(tenantId, entryId)
                .filter(e -> userId.equals(e.getUserId()))
                .orElseThrow(() -> new IllegalArgumentException("Entry not found: " + entryId));
        if (entry.getStatus() != EntryStatus.PUBLISHED) {
            throw new IllegalArgumentException("Only PUBLISHED entries can be added to a collection");
        }

        Collection collection = opt.get();
        List<CollectionItem> items = new ArrayList<>(collection.getItems());

        // Prevent duplicates among active records (a removed record is history, not a duplicate)
        boolean alreadyPresent = items.stream().anyMatch(i -> i.isActive() && i.getEntryId().equals(entryId));
        if (alreadyPresent) {
            return true; // idempotent
        }

        int nextPosition = items.stream().filter(CollectionItem::isActive)
                .mapToInt(CollectionItem::positionOrMax).max().orElse(-1) + 1;
        items.add(new CollectionItem(entryId, nextPosition, LocalDateTime.now(ZoneOffset.UTC)));
        collection.setItems(items);
        collectionRepository.save(collection);
        return true;
    }

    public boolean removeItem(String tenantId, String userId, String collectionId, String entryId) {
        Optional<Collection> opt = collectionRepository.findByTenantIdAndId(tenantId, collectionId);
        if (opt.isEmpty() || !opt.get().getUserId().equals(userId)) {
            return false;
        }

        Collection collection = opt.get();
        List<CollectionItem> items = new ArrayList<>(collection.getItems());
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        boolean removed = false;
        for (CollectionItem i : items) {
            if (i.isActive() && i.getEntryId().equals(entryId)) {
                i.setRemovedAt(now);
                i.setPosition(null);
                removed = true;
            }
        }
        if (!removed) {
            return false;
        }

        reindexActive(items);
        collection.setItems(items);
        collectionRepository.save(collection);
        return true;
    }

    public boolean reorderItems(String tenantId, String userId, String collectionId, List<String> entryIds) {
        Optional<Collection> opt = collectionRepository.findByTenantIdAndId(tenantId, collectionId);
        if (opt.isEmpty() || !opt.get().getUserId().equals(userId)) {
            return false;
        }

        Collection collection = opt.get();
        List<CollectionItem> active = collection.activeItems();
        Set<String> currentEntryIds = active.stream()
                .map(CollectionItem::getEntryId).collect(Collectors.toSet());

        // Verify all entryIds are exactly the current active items
        if (entryIds.size() != currentEntryIds.size() || !currentEntryIds.equals(Set.copyOf(entryIds))) {
            throw new IllegalArgumentException("Provided entryIds don't match current collection items");
        }

        Map<String, Integer> newPosition = new java.util.HashMap<>();
        for (int i = 0; i < entryIds.size(); i++) {
            newPosition.put(entryIds.get(i), i);
        }
        List<CollectionItem> items = new ArrayList<>(collection.getItems());
        for (CollectionItem i : items) {
            if (i.isActive()) {
                i.setPosition(newPosition.get(i.getEntryId()));
            }
        }
        collection.setItems(items);
        collectionRepository.save(collection);
        return true;
    }

    /** Re-numbers the positions of the active records in their current order; removed records are untouched. */
    private static void reindexActive(List<CollectionItem> items) {
        int p = 0;
        for (CollectionItem i : items.stream().filter(CollectionItem::isActive)
                .sorted(java.util.Comparator.comparingInt(CollectionItem::positionOrMax)).toList()) {
            i.setPosition(p++);
        }
    }

    // ── Queries ──

    /** Public feed: PUBLISHED + PUBLIC collections */
    public CollectionPageResponse getPublicCollections(String tenantId, String userId, int page, int size) {
        Page<Collection> collectionPage = collectionRepository.findByTenantIdAndStatusAndVisibility(
                tenantId, CollectionStatus.PUBLISHED, MediaVisibility.PUBLIC, PageRequest.of(page, size));

        List<CollectionResponse> items = resolveLockedState(tenantId, userId, collectionPage.getContent());

        return new CollectionPageResponse(items, page, size,
                collectionPage.getTotalElements(), collectionPage.getTotalPages());
    }

    /** Public profile: PUBLISHED + PUBLIC collections by author username */
    public CollectionPageResponse getPublicCollectionsByUsername(String tenantId, String username, String userId, int page, int size) {
        Page<Collection> collectionPage = collectionRepository.findByTenantIdAndAuthorUsernameAndStatusAndVisibility(
                tenantId, username, CollectionStatus.PUBLISHED, MediaVisibility.PUBLIC, PageRequest.of(page, size));

        List<CollectionResponse> items = resolveLockedState(tenantId, userId, collectionPage.getContent());

        return new CollectionPageResponse(items, page, size,
                collectionPage.getTotalElements(), collectionPage.getTotalPages());
    }

    /** Creator dashboard: all collections by user */
    public CollectionPageResponse getMyCollections(String tenantId, String userId, int page, int size) {
        Page<Collection> collectionPage = collectionRepository.findByTenantIdAndUserId(
                tenantId, userId, PageRequest.of(page, size));

        List<CollectionResponse> items = collectionPage.getContent().stream()
                .map(c -> toResponse(c, false, false))
                .toList();

        return new CollectionPageResponse(items, page, size,
                collectionPage.getTotalElements(), collectionPage.getTotalPages());
    }

    /**
     * Collection detail with hydrated entries and per-entry access status.
     * Visibility follows {@link ContentAccessPolicy#evaluateCollection}: a
     * moderation block hides it from everyone; the owner always sees it; the
     * public sees it while {@code PUBLISHED}; a buyer with a confirmed purchase
     * opens it in <b>any</b> status (H2) and additionally sees the items the
     * creator removed after the purchase, which the buyer retains (D-20).
     */
    public Optional<CollectionDetailResponse> getCollectionDetail(String tenantId, String collectionId, String userId) {
        Optional<Collection> opt = collectionRepository.findByTenantIdAndId(tenantId, collectionId);
        if (opt.isEmpty()) {
            return Optional.empty();
        }

        Collection collection = opt.get();
        ContentAccessPolicy.Result access = accessPolicy.evaluateCollection(tenantId, collection, userId);
        boolean isOwner = access.owner();
        boolean hasCollEntitlement = access.entitled();

        // Blocked (H3) or hidden from this viewer: a public, paid, unpurchased
        // collection is still shown (the page is the paywall).
        if (!access.allowed() && access.decision() != AccessDecision.DENIED_LOCKED) {
            return Optional.empty();
        }

        final boolean collLocked = collection.isPaid() && !isOwner && !hasCollEntitlement;
        final boolean collUnlocked = collection.isPaid() && !isOwner && hasCollEntitlement;

        // Items to show: active records for everyone; a buyer also gets the
        // records removed at or after their right started (retained, D-20).
        List<CollectionItem> activeItems = collection.activeItems();
        List<CollectionItem> retainedItems = hasCollEntitlement
                ? collection.itemsCoveredBy(access.rightStart()).stream().filter(i -> !i.isActive()).toList()
                : List.of();
        List<String> entryIds = new ArrayList<>();
        activeItems.forEach(i -> entryIds.add(i.getEntryId()));
        retainedItems.forEach(i -> { if (!entryIds.contains(i.getEntryId())) entryIds.add(i.getEntryId()); });

        Map<String, Entry> entriesById = entryIds.isEmpty() ? Map.of()
                : entryRepository.findByTenantIdAndIdIn(tenantId, entryIds).stream()
                        .collect(Collectors.toMap(Entry::getId, e -> e));

        // Batch-check individual entry entitlements (only if user doesn't have collection access)
        Set<String> entitledEntryIds = Set.of();
        if (!collUnlocked && !isOwner && userId != null) {
            List<String> paidEntryIds = entriesById.values().stream()
                    .filter(Entry::isPaid)
                    .map(Entry::getId)
                    .toList();
            entitledEntryIds = entitlementRepository.findEntitledEntryIds(
                    tenantId, userId, paidEntryIds, EntitlementStatus.ACTIVE);
        }

        Set<String> finalEntitledEntryIds = entitledEntryIds;
        java.util.function.Function<CollectionItem, CollectionDetailResponse.CollectionEntryItem> toItem = item -> {
            Entry entry = entriesById.get(item.getEntryId());
            boolean entryLocked;
            boolean entryUnlocked;
            if (!entry.isPaid() || isOwner || collUnlocked) {
                entryLocked = false;
                entryUnlocked = entry.isPaid();
            } else {
                entryUnlocked = finalEntitledEntryIds.contains(entry.getId());
                entryLocked = !entryUnlocked;
            }
            return new CollectionDetailResponse.CollectionEntryItem(
                    entry.getId(),
                    item.getPosition() != null ? item.getPosition() : -1,
                    entry.getType() != null ? entry.getType().name().toLowerCase() : "resource",
                    entry.getTitle(),
                    entry.getDescription(),
                    entry.getAuthorUsername(),
                    entry.getThumbnailR2Key(),
                    entry.getDurationSec(),
                    entry.isPaid(),
                    entry.getPriceXlm(),
                    entryLocked,
                    entryUnlocked,
                    entry.getThumbnailVariantsPrefix(),
                    entry.isBlocked(),
                    !item.isActive()
            );
        };
        // The owner sees every active item; others only PUBLISHED entries —
        // except a buyer, who keeps their items in any entry status (H3).
        java.util.function.Predicate<CollectionItem> visible = item -> {
            Entry e = entriesById.get(item.getEntryId());
            return e != null && (isOwner || hasCollEntitlement || e.getStatus() == EntryStatus.PUBLISHED);
        };
        List<CollectionDetailResponse.CollectionEntryItem> entryItems = activeItems.stream()
                .filter(visible).map(toItem).toList();
        List<CollectionDetailResponse.CollectionEntryItem> retainedEntryItems = retainedItems.stream()
                .filter(visible).map(toItem).toList();

        return Optional.of(new CollectionDetailResponse(
                collection.getId(),
                collection.getTitle(),
                collection.getDescription(),
                collection.getCollectionType() != null ? collection.getCollectionType().name() : null,
                collection.getCoverR2Key(),
                collection.getStatus() != null ? collection.getStatus().name() : null,
                collection.getVisibility() != null ? collection.getVisibility().name() : null,
                collection.getAuthorUsername(),
                collection.getAuthorAvatarUrl(),
                collection.getAuthorBadge(),
                collection.getPublishedAt() != null ? collection.getPublishedAt().format(ISO_FORMATTER) : null,
                collection.isPaid(),
                collection.getPriceXlm(),
                collection.getPriceUsd(),
                collection.getPriceCurrency() != null ? collection.getPriceCurrency().name() : null,
                collection.activeItemCount(),
                collLocked,
                collUnlocked,
                isOwner,
                collection.getContentLanguage(),
                entryItems,
                collection.getCoverVariantsPrefix(),
                retainedEntryItems
        ));
    }

    /** True when the collection exists and is under a moderation block (H3). */
    public boolean isBlocked(String tenantId, String collectionId) {
        return collectionRepository.findByTenantIdAndId(tenantId, collectionId)
                .map(Collection::isBlocked)
                .orElse(false);
    }

    /** Find purchasable collections containing a specific entry (for COLLECTION_ONLY entries) */
    public List<CollectionResponse> getCollectionsContainingEntry(String tenantId, String entryId) {
        return collectionRepository.findByTenantIdAndStatusAndItemsEntryId(
                        tenantId, CollectionStatus.PUBLISHED, entryId)
                .stream()
                .filter(Collection::isPaid)
                // the query also matches removed membership records; only live ones are purchasable
                .filter(c -> c.activeItems().stream().anyMatch(i -> entryId.equals(i.getEntryId())))
                .map(c -> toResponse(c, true, false))
                .toList();
    }

    // ── Cover Upload ──

    /**
     * Generates a presigned PUT URL for uploading a collection cover image.
     * R2 key pattern: public/collections/{collectionId}/cover/{uuid}-{filename}
     */
    public record CoverUploadResult(String presignedUrl, String r2Key) {}

    public CoverUploadResult initCoverUpload(String tenantId, String userId,
                                              String collectionId, String fileName, String contentType) {
        Collection collection = collectionRepository.findByTenantIdAndId(tenantId, collectionId)
                .orElseThrow(() -> new IllegalArgumentException("Collection not found"));

        if (!collection.getUserId().equals(userId)) {
            throw new IllegalArgumentException("Not the collection owner");
        }

        String sanitizedFileName = fileName.replaceAll("[^a-zA-Z0-9._-]", "_");
        String r2Key = "public/collections/" + collectionId + "/cover/"
                + UUID.randomUUID() + "-" + sanitizedFileName;

        String presignedUrl = r2PresignedUrlService.generatePresignedPutUrl(r2Key, contentType);
        logger.info("Cover upload initiated: collectionId={}, r2Key={}", collectionId, r2Key);
        return new CoverUploadResult(presignedUrl, r2Key);
    }

    /**
     * Finalizes a cover upload by denormalizing the R2 key on the collection.
     */
    public boolean finalizeCoverUpload(String tenantId, String userId,
                                        String collectionId, String r2Key) {
        Optional<Collection> opt = collectionRepository.findByTenantIdAndId(tenantId, collectionId);
        if (opt.isEmpty() || !opt.get().getUserId().equals(userId)) {
            return false;
        }

        Collection collection = opt.get();
        collection.setCoverR2Key(r2Key);
        collectionRepository.save(collection);
        logger.info("Cover upload finalized: collectionId={}, r2Key={}", collectionId, r2Key);
        return true;
    }

    /**
     * Compute locked/unlocked per collection for listing endpoints.
     * If userId is null (unauthenticated), all paid collections are locked.
     */
    private List<CollectionResponse> resolveLockedState(String tenantId, String userId, List<Collection> collections) {
        // Collect paid non-owned collection IDs for batch entitlement check
        List<Collection> paidNonOwned = collections.stream()
                .filter(c -> c.isPaid() && (userId == null || !userId.equals(c.getUserId())))
                .toList();

        Set<String> entitledIds = Set.of();
        if (userId != null && !paidNonOwned.isEmpty()) {
            List<String> paidIds = paidNonOwned.stream().map(Collection::getId).toList();
            entitledIds = entitlementRepository.findEntitledCollectionIds(
                    tenantId, userId, paidIds, EntitlementStatus.ACTIVE);
        }

        Set<String> finalEntitledIds = entitledIds;
        return collections.stream().map(c -> {
            boolean isOwner = userId != null && userId.equals(c.getUserId());
            boolean locked = c.isPaid() && !isOwner && !finalEntitledIds.contains(c.getId());
            boolean unlocked = c.isPaid() && (isOwner || finalEntitledIds.contains(c.getId()));
            return toResponse(c, locked, unlocked);
        }).toList();
    }

    // ── Helpers ──

    private CollectionResponse toResponse(Collection collection, boolean locked, boolean unlocked) {
        return new CollectionResponse(
                collection.getId(),
                collection.getTitle(),
                collection.getDescription(),
                collection.getCollectionType() != null ? collection.getCollectionType().name() : null,
                collection.getCoverR2Key(),
                collection.getStatus() != null ? collection.getStatus().name() : null,
                collection.getVisibility() != null ? collection.getVisibility().name() : null,
                collection.getAuthorUsername(),
                collection.getAuthorAvatarUrl(),
                collection.getPublishedAt() != null ? collection.getPublishedAt().format(ISO_FORMATTER) : null,
                collection.isPaid(),
                collection.getPriceXlm(),
                collection.getPriceUsd(),
                collection.getPriceCurrency() != null ? collection.getPriceCurrency().name() : null,
                collection.activeItemCount(),
                locked,
                unlocked,
                collection.getContentLanguage(),
                collection.getCoverVariantsPrefix()
        );
    }
}
