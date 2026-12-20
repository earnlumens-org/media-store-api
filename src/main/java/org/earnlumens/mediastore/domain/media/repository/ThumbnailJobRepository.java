package org.earnlumens.mediastore.domain.media.repository;

import org.earnlumens.mediastore.domain.media.model.ThumbnailJob;
import org.earnlumens.mediastore.domain.media.model.ThumbnailJobKind;
import org.earnlumens.mediastore.domain.media.model.ThumbnailJobStatus;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/** Repository contract for thumbnail-processing jobs. */
public interface ThumbnailJobRepository {

    ThumbnailJob save(ThumbnailJob job);

    Optional<ThumbnailJob> findByTenantIdAndId(String tenantId, String id);

    /** Find jobs in a given status across ALL tenants. Platform-level use only (dispatcher / monitoring). */
    List<ThumbnailJob> findAllByStatus(ThumbnailJobStatus status, int limit);

    /** Find stuck jobs across ALL tenants for the watchdog. */
    List<ThumbnailJob> findAllStaleJobs(LocalDateTime heartbeatBefore, int limit);

    /** Find an active (non-terminal) job for a given owner + kind. */
    /**
     * Atomically claims a PENDING job for dispatch: {@code PENDING → DISPATCHED}
     * in one conditional write, stamping {@code dispatchedAt} and
     * {@code lastHeartbeat} with {@code claimedAt}. Of several dispatchers
     * looking at the same job, exactly one gets it.
     *
     * @return the job as stored after the claim, or empty if it was no longer PENDING
     */
    Optional<ThumbnailJob> claimForDispatch(String tenantId, String jobId, LocalDateTime claimedAt);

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

    Optional<ThumbnailJob> findActiveByTenantIdAndOwnerIdAndKind(String tenantId, String ownerId, ThumbnailJobKind kind);
}
