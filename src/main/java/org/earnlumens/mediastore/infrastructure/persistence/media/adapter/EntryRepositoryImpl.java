package org.earnlumens.mediastore.infrastructure.persistence.media.adapter;

import org.earnlumens.mediastore.domain.media.model.Entry;
import org.earnlumens.mediastore.domain.media.model.EntryStatus;
import org.earnlumens.mediastore.domain.media.model.EntryType;
import org.earnlumens.mediastore.domain.media.repository.EntryRepository;
import org.earnlumens.mediastore.infrastructure.persistence.media.entity.EntryEntity;
import org.earnlumens.mediastore.infrastructure.persistence.media.mapper.EntryMapper;
import org.earnlumens.mediastore.infrastructure.persistence.media.repository.EntryMongoRepository;
import org.bson.Document;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndReplaceOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public class EntryRepositoryImpl implements EntryRepository {

    private final EntryMongoRepository entryMongoRepository;
    private final EntryMapper entryMapper;
    private final MongoTemplate mongoTemplate;

    public EntryRepositoryImpl(EntryMongoRepository entryMongoRepository, EntryMapper entryMapper,
                               MongoTemplate mongoTemplate) {
        this.entryMongoRepository = entryMongoRepository;
        this.entryMapper = entryMapper;
        this.mongoTemplate = mongoTemplate;
    }

    @Override
    public Optional<Entry> findByTenantIdAndId(String tenantId, String id) {
        return entryMongoRepository.findByTenantIdAndId(tenantId, id)
                .map(entryMapper::toModel);
    }

    @Override
    public Page<Entry> findByTenantIdAndStatus(String tenantId, EntryStatus status, Pageable pageable) {
        return entryMongoRepository.findByTenantIdAndStatusOrderByPublishedAtDesc(tenantId, status.name(), pageable)
                .map(entryMapper::toModel);
    }

    @Override
    public Page<Entry> findByTenantIdAndSpaceIdAndStatus(String tenantId, String spaceId, EntryStatus status, Pageable pageable) {
        // Dynamic dotted-path sort: entries released by the publishing-block
        // scheduler carry spacePublishedAt.<spaceId>; missing fields sort last
        // in a descending sort, so legacy entries follow queue-published ones.
        Criteria criteria = Criteria.where("tenantId").is(tenantId)
                .and("spaceIds").is(spaceId)
                .and("status").is(status.name());
        Query query = Query.query(criteria)
                .with(Sort.by(Sort.Order.desc("spacePublishedAt." + spaceId), Sort.Order.desc("publishedAt")))
                .with(pageable);
        List<Entry> content = mongoTemplate.find(query, EntryEntity.class).stream()
                .map(entryMapper::toModel)
                .toList();
        long total = mongoTemplate.count(Query.query(criteria), EntryEntity.class);
        return new PageImpl<>(content, pageable, total);
    }

    @Override
    public boolean addSpacePublication(String tenantId, String entryId, String spaceId, LocalDateTime spacePublishedAt) {
        // Idempotency: when the per-space timestamp already exists (scheduler
        // crash-rerun, or another instance at the same time), the entry counts as
        // published — never re-stamped, so its feed position is stable.
        String field = "spacePublishedAt." + spaceId;
        Query notYet = Query.query(Criteria.where("tenantId").is(tenantId)
                .and("_id").is(entryId)
                .and("status").is(EntryStatus.PUBLISHED.name())
                .and(field).exists(false));
        Update update = new Update()
                .addToSet("spaceIds", spaceId)
                .set(field, spacePublishedAt);
        if (mongoTemplate.updateFirst(notYet, update, EntryEntity.class).getMatchedCount() > 0) {
            return true;
        }
        Query already = Query.query(Criteria.where("tenantId").is(tenantId)
                .and("_id").is(entryId)
                .and("status").is(EntryStatus.PUBLISHED.name())
                .and(field).exists(true));
        return mongoTemplate.exists(already, EntryEntity.class);
    }

    @Override
    public void moveSpacePublication(String tenantId, String entryId, String spaceId,
                                     LocalDateTime from, LocalDateTime to, LocalDateTime spacePublishedAt) {
        String field = "spacePublishedAt." + spaceId;
        Query query = Query.query(Criteria.where("tenantId").is(tenantId)
                .and("_id").is(entryId)
                .and(field).gte(from).lt(to));
        mongoTemplate.updateFirst(query, new Update().set(field, spacePublishedAt), EntryEntity.class);
    }

    @Override
    public Page<Entry> findByTenantIdAndAuthorUsernameAndStatus(String tenantId, String authorUsername, EntryStatus status, Pageable pageable) {
        // Case-insensitive lookup via the denormalized authorUsernameLower field,
        // which is index-backed (unlike the previous IgnoreCase regex query).
        return entryMongoRepository.findByTenantIdAndAuthorUsernameLowerAndStatusOrderByPublishedAtDesc(
                tenantId, authorUsername.toLowerCase(java.util.Locale.ROOT), status.name(), pageable)
                .map(entryMapper::toModel);
    }

    @Override
    public Page<Entry> findByTenantIdAndAuthorUsernameAndStatusAndType(String tenantId, String authorUsername, EntryStatus status, EntryType type, Pageable pageable) {
        return entryMongoRepository.findByTenantIdAndAuthorUsernameLowerAndStatusAndTypeOrderByPublishedAtDesc(
                tenantId, authorUsername.toLowerCase(java.util.Locale.ROOT), status.name(), type.name(), pageable)
                .map(entryMapper::toModel);
    }

    @Override
    public Page<Entry> findByTenantIdAndUserId(String tenantId, String userId, Pageable pageable) {
        return entryMongoRepository.findByTenantIdAndUserIdOrderByCreatedAtDesc(tenantId, userId, pageable)
                .map(entryMapper::toModel);
    }

    @Override
    public Page<Entry> findByTenantIdAndUserIdAndStatusNot(String tenantId, String userId, EntryStatus excludeStatus, Pageable pageable) {
        return entryMongoRepository.findByTenantIdAndUserIdAndStatusNotOrderByCreatedAtDesc(tenantId, userId, excludeStatus.name(), pageable)
                .map(entryMapper::toModel);
    }

    @Override
    public Page<Entry> findByTenantIdAndUserIdAndStatus(String tenantId, String userId, EntryStatus status, Pageable pageable) {
        return entryMongoRepository.findByTenantIdAndUserIdAndStatusOrderByCreatedAtDesc(tenantId, userId, status.name(), pageable)
                .map(entryMapper::toModel);
    }

    @Override
    public Page<Entry> findByTenantIdAndUserIdAndType(String tenantId, String userId, EntryType type, Pageable pageable) {
        return entryMongoRepository.findByTenantIdAndUserIdAndTypeOrderByCreatedAtDesc(tenantId, userId, type.name(), pageable)
                .map(entryMapper::toModel);
    }

    @Override
    public Page<Entry> findByTenantIdAndUserIdAndStatusNotAndType(String tenantId, String userId, EntryStatus excludeStatus, EntryType type, Pageable pageable) {
        return entryMongoRepository.findByTenantIdAndUserIdAndStatusNotAndTypeOrderByCreatedAtDesc(tenantId, userId, excludeStatus.name(), type.name(), pageable)
                .map(entryMapper::toModel);
    }

    @Override
    public Page<Entry> findByTenantIdAndUserIdAndStatusAndType(String tenantId, String userId, EntryStatus status, EntryType type, Pageable pageable) {
        return entryMongoRepository.findByTenantIdAndUserIdAndStatusAndTypeOrderByCreatedAtDesc(tenantId, userId, status.name(), type.name(), pageable)
                .map(entryMapper::toModel);
    }

    @Override
    public List<Entry> findByTenantIdAndIdIn(String tenantId, List<String> ids) {
        return entryMongoRepository.findByTenantIdAndIdIn(tenantId, ids)
                .stream()
                .map(entryMapper::toModel)
                .toList();
    }

    @Override
    public List<Entry> findByTenantIdAndStatus(String tenantId, EntryStatus status) {
        return entryMongoRepository.findByTenantIdAndStatus(tenantId, status.name())
                .stream()
                .map(entryMapper::toModel)
                .toList();
    }

    @Override
    public List<Entry> findByTenantIdAndStatusAndCreatedAtBefore(String tenantId, EntryStatus status, LocalDateTime cutoff) {
        return entryMongoRepository.findByTenantIdAndStatusAndCreatedAtBefore(tenantId, status.name(), cutoff)
                .stream()
                .map(entryMapper::toModel)
                .toList();
    }

    @Override
    public List<Entry> findByTenantIdAndStatusAndType(String tenantId, EntryStatus status, EntryType type) {
        return entryMongoRepository.findByTenantIdAndStatusAndType(tenantId, status.name(), type.name())
                .stream()
                .map(entryMapper::toModel)
                .toList();
    }

    @Override
    public void incrementViewCount(String tenantId, String entryId) {
        entryMongoRepository.incrementViewCount(tenantId, entryId);
    }

    @Override
    public java.util.Map<String, Long> getOwnerStats(String tenantId, String userId) {
        return entryMongoRepository.getOwnerStats(tenantId, userId);
    }

    @Override
    public long countByTenantIdAndUserIdAndCreatedAtAfter(String tenantId, String userId, LocalDateTime after) {
        return entryMongoRepository.countByTenantIdAndUserIdAndCreatedAtAfter(tenantId, userId, after);
    }

    @Override
    public long countByTenantIdAndUserIdAndStatus(String tenantId, String userId, EntryStatus status) {
        return entryMongoRepository.countByTenantIdAndUserIdAndStatus(tenantId, userId, status.name());
    }

    @Override
    public Entry save(Entry entry) {
        EntryEntity entity = entryMapper.toEntity(entry);
        EntryEntity saved = entity.getId() == null
                ? entryMongoRepository.save(entity) : replaceKeepingItsSpaces(entity);
        return entryMapper.toModel(saved);
    }

    /**
     * Saving replaces the whole document, and whoever saves may have loaded it
     * before it was published to a space: their copy would take back a publication
     * that somebody may have paid for. Which spaces an entry is in is only written
     * by {@link #addSpacePublication} and {@link #moveSpacePublication}.
     */
    private EntryEntity replaceKeepingItsSpaces(EntryEntity entity) {
        Query byId = Query.query(Criteria.where("_id").is(entity.getId()));
        String collection = mongoTemplate.getCollectionName(EntryEntity.class);
        for (int attempt = 0; attempt < 10; attempt++) {
            Document stored = mongoTemplate.findOne(byId, Document.class, collection);
            if (stored == null) {
                return entryMongoRepository.save(entity);
            }
            EntryEntity current = mongoTemplate.getConverter().read(EntryEntity.class, stored);
            entity.setSpaceIds(current.getSpaceIds());
            entity.setSpacePublishedAt(current.getSpacePublishedAt());
            Query unchanged = Query.query(Criteria.where("_id").is(entity.getId())
                    .and("spacePublishedAt").is(stored.get("spacePublishedAt")));
            EntryEntity saved = mongoTemplate.findAndReplace(
                    unchanged, entity, FindAndReplaceOptions.options().returnNew());
            if (saved != null) {
                return saved;
            }
        }
        throw new OptimisticLockingFailureException("Entry " + entity.getId() + " kept changing; not saved");
    }

    @Override
    public void deleteByTenantIdAndId(String tenantId, String id) {
        entryMongoRepository.findByTenantIdAndId(tenantId, id)
                .ifPresent(entity -> entryMongoRepository.deleteById(entity.getId()));
    }

    @Override
    public long updateAuthorInfoByUserId(String tenantId, String userId, String newUsername, String newAvatarUrl) {
        return entryMongoRepository.updateAuthorInfoByUserId(tenantId, userId, newUsername, newAvatarUrl);
    }

    @Override
    public java.util.List<org.bson.Document> findStudioItems(String tenantId, String userId,
                                                              String status, String type, String search,
                                                              String sort, int skip, int limit) {
        return entryMongoRepository.findStudioItems(tenantId, userId, status, type, search, sort, skip, limit);
    }

    @Override
    public long countStudioItems(String tenantId, String userId,
                                 String status, String type, String search) {
        return entryMongoRepository.countStudioItems(tenantId, userId, status, type, search);
    }

    @Override
    public java.util.List<org.bson.Document> findProfileFeedItems(String tenantId, String authorUsername,
                                                                    String type, String search, String sort,
                                                                    int skip, int limit) {
        return entryMongoRepository.findProfileFeedItems(tenantId, authorUsername, type, search, sort, skip, limit);
    }

    @Override
    public long countProfileFeedItems(String tenantId, String authorUsername,
                                       String type, String search) {
        return entryMongoRepository.countProfileFeedItems(tenantId, authorUsername, type, search);
    }

    @Override
    public java.util.List<org.bson.Document> findPurchasedFeedItems(String tenantId,
                                                                      java.util.Set<String> entryIds, java.util.Set<String> collectionIds,
                                                                      String type, String search, String sort,
                                                                      int skip, int limit) {
        return entryMongoRepository.findPurchasedFeedItems(tenantId, entryIds, collectionIds, type, search, sort, skip, limit);
    }

    @Override
    public long countPurchasedFeedItems(String tenantId,
                                         java.util.Set<String> entryIds, java.util.Set<String> collectionIds,
                                         String type, String search) {
        return entryMongoRepository.countPurchasedFeedItems(tenantId, entryIds, collectionIds, type, search);
    }

    @Override
    public org.bson.Document findExploreFeed(String tenantId, String type, String pricing, String sort,
                                              org.earnlumens.mediastore.domain.media.model.LanguageFilter languageFilter,
                                              int skip, int limit) {
        return entryMongoRepository.findExploreFeed(tenantId, type, pricing, sort, languageFilter, skip, limit);
    }

    @Override
    public org.bson.Document findCommunityFeed(String tenantId, String badgeKey, String type,
                                                String pricing, String sort,
                                                org.earnlumens.mediastore.domain.media.model.LanguageFilter languageFilter,
                                                int skip, int limit) {
        return entryMongoRepository.findCommunityFeed(tenantId, badgeKey, type, pricing, sort, languageFilter, skip, limit);
    }

    @Override
    public org.bson.Document findSearchFeed(String tenantId, String query, String type, String sort,
                                            int skip, int limit) {
        return entryMongoRepository.findSearchFeed(tenantId, query, type, sort, skip, limit);
    }

    @Override
    public java.util.List<org.bson.Document> searchChannels(String tenantId, String query, int limit) {
        return entryMongoRepository.searchChannels(tenantId, query, limit);
    }

    @Override
    public java.util.List<String> searchSuggestions(String tenantId, String query, int limit) {
        return entryMongoRepository.searchSuggestions(tenantId, query, limit);
    }

    // ── Original First ──────────────────────────────────────────────────────

    @Override
    public List<Entry> findByTenantIdAndContentFingerprint(String tenantId, String contentFingerprint) {
        return entryMongoRepository.findByTenantIdAndContentFingerprint(tenantId, contentFingerprint)
                .stream()
                .map(entryMapper::toModel)
                .toList();
    }

    @Override
    public long countByTenantIdAndUserIdAndStatusNotIn(String tenantId, String userId, List<EntryStatus> excludedStatuses) {
        return entryMongoRepository.countByTenantIdAndUserIdAndStatusNotIn(
                tenantId, userId, excludedStatuses.stream().map(EntryStatus::name).toList());
    }

    @Override
    public long countRemixesByTenantIdAndUserIdAndStatusNotIn(String tenantId, String userId, List<EntryStatus> excludedStatuses) {
        return entryMongoRepository.countByTenantIdAndUserIdAndRemixTrueAndStatusNotIn(
                tenantId, userId, excludedStatuses.stream().map(EntryStatus::name).toList());
    }

    @Override
    public long rebaseRemixGroup(String tenantId, String contentFingerprint,
                                 String newOriginalEntryId, String newOriginalUserId,
                                 String newOriginalAuthorUsername) {
        return entryMongoRepository.rebaseRemixGroup(tenantId, contentFingerprint,
                newOriginalEntryId, newOriginalUserId, newOriginalAuthorUsername);
    }

    @Override
    public long updateVisibilityDemotedForUserRemixes(String tenantId, String userId, boolean demoted) {
        return entryMongoRepository.updateVisibilityDemotedForUserRemixes(tenantId, userId, demoted);
    }
}
