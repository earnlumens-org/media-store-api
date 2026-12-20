package org.earnlumens.mediastore.infrastructure.persistence.media.adapter;

import org.earnlumens.mediastore.domain.media.model.ThumbnailJob;
import org.earnlumens.mediastore.domain.media.model.ThumbnailJobKind;
import org.earnlumens.mediastore.domain.media.model.ThumbnailJobStatus;
import org.earnlumens.mediastore.domain.media.repository.ThumbnailJobRepository;
import org.earnlumens.mediastore.infrastructure.persistence.media.entity.ThumbnailJobEntity;
import org.earnlumens.mediastore.infrastructure.persistence.media.mapper.ThumbnailJobMapper;
import org.earnlumens.mediastore.infrastructure.persistence.media.repository.ThumbnailJobMongoRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public class ThumbnailJobRepositoryImpl implements ThumbnailJobRepository {

    static final String COLLECTION = "thumbnail_jobs";

    private final ThumbnailJobMongoRepository mongoRepository;
    private final ThumbnailJobMapper mapper;
    private final MongoTemplate mongoTemplate;

    public ThumbnailJobRepositoryImpl(ThumbnailJobMongoRepository mongoRepository,
                                      ThumbnailJobMapper mapper,
                                      MongoTemplate mongoTemplate) {
        this.mongoRepository = mongoRepository;
        this.mapper = mapper;
        this.mongoTemplate = mongoTemplate;
    }

    @Override
    public ThumbnailJob save(ThumbnailJob job) {
        var entity = mapper.toEntity(job);
        var saved = mongoRepository.save(entity);
        return mapper.toModel(saved);
    }

    @Override
    public Optional<ThumbnailJob> findByTenantIdAndId(String tenantId, String id) {
        return mongoRepository.findById(id)
                .filter(entity -> tenantId.equals(entity.getTenantId()))
                .map(mapper::toModel);
    }

    @Override
    public List<ThumbnailJob> findAllByStatus(ThumbnailJobStatus status, int limit) {
        return mongoRepository.findByStatusOrderByCreatedAtAsc(status.name(), PageRequest.of(0, limit))
                .stream()
                .map(mapper::toModel)
                .toList();
    }

    @Override
    public List<ThumbnailJob> findAllStaleJobs(LocalDateTime heartbeatBefore, int limit) {
        return mongoRepository.findStaleJobs(heartbeatBefore, PageRequest.of(0, limit))
                .stream()
                .map(mapper::toModel)
                .toList();
    }

    @Override
    public Optional<ThumbnailJob> findActiveByTenantIdAndOwnerIdAndKind(
            String tenantId, String ownerId, ThumbnailJobKind kind) {
        return mongoRepository.findActiveByTenantIdAndOwnerIdAndKind(tenantId, ownerId, kind.name())
                .map(mapper::toModel);
    }

    @Override
    public Optional<ThumbnailJob> claimForDispatch(String tenantId, String jobId, LocalDateTime claimedAt) {
        return JobDispatchClaim.claim(mongoTemplate, COLLECTION, tenantId, jobId, claimedAt)
                .map(doc -> mongoTemplate.getConverter().read(ThumbnailJobEntity.class, doc))
                .map(mapper::toModel);
    }

    @Override
    public boolean releaseDispatchClaim(String tenantId, String jobId, LocalDateTime claimedAt) {
        return JobDispatchClaim.release(mongoTemplate, COLLECTION, tenantId, jobId, claimedAt);
    }

    @Override
    public boolean confirmDispatch(String tenantId, String jobId, LocalDateTime claimedAt, LocalDateTime startedAt) {
        return JobDispatchClaim.confirm(mongoTemplate, COLLECTION, tenantId, jobId, claimedAt, startedAt);
    }
}
