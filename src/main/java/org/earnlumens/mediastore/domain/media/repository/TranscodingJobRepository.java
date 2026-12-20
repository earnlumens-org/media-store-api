package org.earnlumens.mediastore.domain.media.repository;

import org.earnlumens.mediastore.domain.media.model.TranscodingJob;
import org.earnlumens.mediastore.domain.media.model.TranscodingJobStatus;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * Repository contract for transcoding jobs.
 * All methods operate within a single tenant scope.
 */
public interface TranscodingJobRepository {

    TranscodingJob save(TranscodingJob job);

    Optional<TranscodingJob> findByTenantIdAndId(String tenantId, String id);

    Optional<TranscodingJob> findByTenantIdAndAssetId(String tenantId, String assetId);

    /**
     * Find jobs in a given status within a tenant, ordered by createdAt ASC (oldest first).
     * For platform-wide dispatch, iterate over tenants or use the cross-tenant variant.
     */
    List<TranscodingJob> findByTenantIdAndStatus(String tenantId, TranscodingJobStatus status, int limit);

    /**
     * Find jobs in a given status across ALL tenants. Only for platform-level operations
     * (dispatcher, monitoring). Must be called within TenantContext.runWithoutTenant().
     */
    List<TranscodingJob> findAllByStatus(TranscodingJobStatus status, int limit);

    /**
     * Find jobs that are stuck across ALL tenants: status is DISPATCHED or PROCESSING,
     * but lastHeartbeat is older than the given threshold.
     * Only for platform-level watchdog. Must be called within TenantContext.runWithoutTenant().
     */
    List<TranscodingJob> findAllStaleJobs(LocalDateTime heartbeatBefore, int limit);

    /**
     * Atomically claims a PENDING job for dispatch: {@code PENDING → DISPATCHED}
     * in one conditional write, stamping {@code dispatchedAt} and
     * {@code lastHeartbeat} with {@code claimedAt}. Of several dispatchers
     * looking at the same job, exactly one gets it.
     *
     * @return the job as stored after the claim, or empty if it was no longer PENDING
     */
    Optional<TranscodingJob> claimForDispatch(String tenantId, String jobId, LocalDateTime claimedAt);

    /**
     * Gives back a claim whose dispatch failed: {@code DISPATCHED → PENDING},
     * only if the job still carries the claim taken at {@code claimedAt}.
     * Does not count as a retry.
     *
     * @return whether the claim was given back
     */
    boolean releaseDispatchClaim(String tenantId, String jobId, LocalDateTime claimedAt);

    /**
     * The worker of a claimed job has been started: moves {@code lastHeartbeat}
     * to {@code startedAt}, only if the job still carries the claim taken at
     * {@code claimedAt}. Its heartbeat timeout counts from here.
     *
     * @return whether the job still carried the claim
     */
    boolean confirmDispatch(String tenantId, String jobId, LocalDateTime claimedAt, LocalDateTime startedAt);

    /** Find jobs by entry, useful for checking if an entry already has a pending/active job. */
    Optional<TranscodingJob> findActiveByTenantIdAndEntryId(String tenantId, String entryId);

    /** The most recently created job of the entry, terminal ones included. */
    Optional<TranscodingJob> findMostRecentByTenantIdAndEntryId(String tenantId, String entryId);

    /** Whether the asset already has a job, in any status. */
    boolean existsByTenantIdAndAssetId(String tenantId, String assetId);
}
