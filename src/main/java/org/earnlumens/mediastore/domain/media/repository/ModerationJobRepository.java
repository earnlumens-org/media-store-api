package org.earnlumens.mediastore.domain.media.repository;

import org.earnlumens.mediastore.domain.media.model.ModerationJob;
import org.earnlumens.mediastore.domain.media.model.ModerationJobStatus;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * Repository contract for moderation jobs.
 */
public interface ModerationJobRepository {

    ModerationJob save(ModerationJob job);

    Optional<ModerationJob> findByTenantIdAndId(String tenantId, String id);

    /**
     * Find jobs in a given status across ALL tenants. Only for platform-level operations
     * (dispatcher, monitoring). Must be called within TenantContext.runWithoutTenant().
     */
    List<ModerationJob> findAllByStatus(ModerationJobStatus status, int limit);

    /**
     * Find jobs that are stuck across ALL tenants: status is DISPATCHED or PROCESSING,
     * but lastHeartbeat is older than the given threshold.
     */
    List<ModerationJob> findAllStaleJobs(LocalDateTime heartbeatBefore, int limit);

    /**
     * Atomically claims a PENDING job for dispatch: {@code PENDING → DISPATCHED}
     * in one conditional write, stamping {@code dispatchedAt} and
     * {@code lastHeartbeat} with {@code claimedAt}. Of several dispatchers
     * looking at the same job, exactly one gets it.
     *
     * @return the job as stored after the claim, or empty if it was no longer PENDING
     */
    Optional<ModerationJob> claimForDispatch(String tenantId, String jobId, LocalDateTime claimedAt);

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

    /**
     * Atomically moves a still-active job to {@code COMPLETED} and returns
     * whether this caller won. Active = not {@code COMPLETED}/{@code DEAD} and
     * not a cancelled {@code FAILED} (one with {@code completedAt}). Two
     * concurrent worker callbacks for the same job therefore apply the
     * decision exactly once (rev. 19 anomaly: duplicated AI approval).
     */
    boolean claimCompletion(String tenantId, String jobId);

    /** Find an active (non-terminal) job for the given entry. */
    Optional<ModerationJob> findActiveByTenantIdAndEntryId(String tenantId, String entryId);
}
