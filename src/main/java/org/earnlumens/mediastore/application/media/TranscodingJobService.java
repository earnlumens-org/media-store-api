package org.earnlumens.mediastore.application.media;

import org.earnlumens.mediastore.domain.media.model.Asset;
import org.earnlumens.mediastore.domain.media.model.AssetStatus;
import org.earnlumens.mediastore.domain.media.model.Entry;
import org.earnlumens.mediastore.domain.media.model.EntryStatus;
import org.earnlumens.mediastore.domain.media.model.EntryType;
import org.earnlumens.mediastore.domain.media.model.MediaKind;
import org.earnlumens.mediastore.domain.media.model.TranscodingJob;
import org.earnlumens.mediastore.domain.media.model.TranscodingJobStatus;
import org.earnlumens.mediastore.domain.media.port.TranscodingDispatchPort;
import org.earnlumens.mediastore.domain.media.repository.AssetRepository;
import org.earnlumens.mediastore.domain.media.repository.EntryRepository;
import org.earnlumens.mediastore.domain.media.repository.TranscodingJobRepository;
import org.earnlumens.mediastore.infrastructure.config.TranscodingConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Application service for managing transcoding job lifecycle.
 *
 * <p>Every state transition is logged with structured fields for observability.
 * The watchdog calls {@link #recoverStaleJobs()} periodically to detect crashed
 * workers and retry or dead-letter jobs.
 *
 * <p>State machine:
 * <pre>
 *   PENDING ──dispatch──▶ DISPATCHED ──heartbeat──▶ PROCESSING ──complete──▶ COMPLETED
 *      ▲                      │                         │
 *      └────retry─────────────┘─────────────────────────┘
 *                                                        │
 *                          ┌──(retries exhausted)────────┘
 *                          ▼
 *                         DEAD
 * </pre>
 */
@Service
public class TranscodingJobService {

    private static final Logger logger = LoggerFactory.getLogger(TranscodingJobService.class);

    private final TranscodingJobRepository jobRepository;
    private final AssetRepository assetRepository;
    private final EntryRepository entryRepository;
    private final TranscodingConfig config;
    private final TranscodingDispatchPort dispatchPort;

    /**
     * Jobs this instance is dispatching right now: claimed, with the call to
     * Cloud Run not yet returned. Such a job is DISPATCHED with no heartbeat
     * from any worker, which is what a silent worker looks like. The watchdog
     * skips them, or a dispatch slower than the heartbeat timeout — the
     * instance has no CPU outside requests — would have the job re-queued and
     * dispatched a second time (EL-CON-001).
     *
     * <p>Counted per job id rather than kept as a set: if two threads of this
     * instance ever tried the same job, the one that lost the claim must not
     * take the winner's job off the watchdog's list when it returns.
     */
    private final ConcurrentHashMap<String, Integer> dispatchesInFlight = new ConcurrentHashMap<>();

    public TranscodingJobService(TranscodingJobRepository jobRepository,
                                  AssetRepository assetRepository,
                                  EntryRepository entryRepository,
                                  TranscodingConfig config,
                                  TranscodingDispatchPort dispatchPort) {
        this.jobRepository = jobRepository;
        this.assetRepository = assetRepository;
        this.entryRepository = entryRepository;
        this.config = config;
        this.dispatchPort = dispatchPort;
    }

    // ─── Job creation (called by EntryUploadService) ───────────

    /**
     * Persists a new transcoding job. The job must be PENDING.
     *
     * @param job the job to create (status must be PENDING)
     * @return the saved job with generated ID
     */
    public TranscodingJob createJob(TranscodingJob job) {
        TranscodingJob saved = jobRepository.save(job);
        logger.info("Created transcoding job: id={}, asset={}, entry={}, tenant={}",
                saved.getId(), saved.getAssetId(), saved.getEntryId(), saved.getTenantId());
        return saved;
    }

    // ─── Dispatch (called by TranscodingDispatcher) ────────────

    /**
     * Picks up PENDING jobs and dispatches them to the Cloud Run worker.
     *
     * @return number of jobs successfully dispatched
     */
    public int dispatchPendingJobs() {
        List<TranscodingJob> pending = jobRepository.findAllByStatus(
                TranscodingJobStatus.PENDING, config.getDispatchBatchSize());

        if (pending.isEmpty()) {
            return 0;
        }

        int dispatched = 0;
        for (TranscodingJob job : pending) {
            try {
                if (dispatchJob(job)) {
                    dispatched++;
                }
            } catch (Exception e) {
                logger.error("Failed to dispatch job id={}, asset={}: {}",
                        job.getId(), job.getAssetId(), e.getMessage(), e);
            }
        }

        if (dispatched > 0) {
            logger.info("Dispatched {}/{} pending transcoding job(s)", dispatched, pending.size());
        }
        return dispatched;
    }

    /**
     * Claims a single job and dispatches it to the Cloud Run worker.
     *
     * <p>The claim comes first and is atomic: the job is already DISPATCHED in
     * the database before a worker is started for it, so no other dispatcher
     * can start a second one (EL-CON-001). If the dispatch fails the claim is
     * given back and the job is PENDING again for the next cycle, at no cost in
     * retries. Once it succeeds the claim is confirmed: the worker's heartbeat
     * timeout counts from that instant.
     *
     * <p>While this runs the job is in {@link #dispatchesInFlight}, so the
     * watchdog of this instance leaves it alone however long the dispatch takes.
     *
     * @return whether this caller dispatched the job; {@code false} when it
     *         was no longer PENDING because another dispatcher claimed it
     */
    private boolean dispatchJob(TranscodingJob pending) {
        dispatchesInFlight.merge(pending.getId(), 1, Integer::sum);
        try {
            return claimAndDispatch(pending);
        } finally {
            dispatchesInFlight.computeIfPresent(pending.getId(), (id, count) -> count > 1 ? count - 1 : null);
        }
    }

    private boolean claimAndDispatch(TranscodingJob pending) {
        Optional<TranscodingJob> claimed = jobRepository.claimForDispatch(
                pending.getTenantId(), pending.getId(), LocalDateTime.now());
        if (claimed.isEmpty()) {
            logger.info("Transcoding job id={} is no longer PENDING — already claimed, not dispatching",
                    pending.getId());
            return false;
        }

        TranscodingJob job = claimed.get();
        try {
            dispatchPort.dispatch(job);
        } catch (RuntimeException e) {
            releaseDispatchClaim(job);
            throw e;
        }
        confirmDispatch(job);

        logger.info("Job dispatched: id={}, asset={}, entry={}, tenant={}",
                job.getId(), job.getAssetId(), job.getEntryId(), job.getTenantId());
        return true;
    }

    /**
     * The worker has been started: its heartbeat timeout counts from now, not
     * from the claim. Never throws: the job is dispatched either way, and
     * without this write the worker just has less time to report in.
     */
    private void confirmDispatch(TranscodingJob job) {
        try {
            if (!jobRepository.confirmDispatch(
                    job.getTenantId(), job.getId(), job.getDispatchedAt(), LocalDateTime.now())) {
                logger.info("Transcoding job id={}: dispatched, and it no longer carried this claim when the "
                        + "dispatch returned — its worker has already reported in, or it was re-queued meanwhile",
                        job.getId());
            }
        } catch (RuntimeException e) {
            logger.warn("Transcoding job id={}: dispatched, but the claim could not be confirmed ({}) — "
                    + "its heartbeat timeout counts from the claim", job.getId(), e.getMessage());
        }
    }

    /**
     * Gives back the claim of a job whose dispatch failed. Never throws: the
     * dispatch failure is the error to report. A claim that cannot be given
     * back leaves the job DISPATCHED with no worker; the watchdog recovers it
     * after the heartbeat timeout.
     */
    private void releaseDispatchClaim(TranscodingJob job) {
        try {
            if (!jobRepository.releaseDispatchClaim(job.getTenantId(), job.getId(), job.getDispatchedAt())) {
                logger.warn("Transcoding job id={}: dispatch failed and its claim was no longer held — left as is",
                        job.getId());
            }
        } catch (RuntimeException e) {
            logger.error("Transcoding job id={}: dispatch failed and its claim could not be released ({}) — "
                            + "the watchdog recovers it after the heartbeat timeout",
                    job.getId(), e.getMessage());
        }
    }

    // ─── Heartbeat (called by TranscodingCallbackController) ───

    /**
     * Updates the heartbeat timestamp for a running job.
     * The first heartbeat from the worker transitions DISPATCHED → PROCESSING.
     *
     * @param jobId the transcoding job ID
     */
    public void heartbeat(String jobId, String tenantId) {
        Optional<TranscodingJob> opt = jobRepository.findByTenantIdAndId(tenantId, jobId);
        if (opt.isEmpty()) {
            logger.warn("heartbeat: job not found id={}", jobId);
            return;
        }

        TranscodingJob job = opt.get();

        if (job.getStatus() == TranscodingJobStatus.DISPATCHED) {
            job.setStatus(TranscodingJobStatus.PROCESSING);
            job.setProcessingStartedAt(LocalDateTime.now());
            logger.info("heartbeat: job {} transitioned DISPATCHED → PROCESSING", jobId);
        }

        job.setLastHeartbeat(LocalDateTime.now());
        jobRepository.save(job);
    }

    // ─── Stale-job recovery (called by Watchdog) ───────────────

    /**
     * Finds jobs that are DISPATCHED or PROCESSING but haven't sent a heartbeat
     * within the configured timeout. For each stale job, either retries it
     * (reset to PENDING) or marks it DEAD if retries are exhausted.
     *
     * @return number of stale jobs recovered
     */
    public int recoverStaleJobs() {
        LocalDateTime cutoff = LocalDateTime.now()
                .minusSeconds(config.getHeartbeatTimeoutSeconds());

        List<TranscodingJob> staleJobs = jobRepository.findAllStaleJobs(
                cutoff, config.getStaleBatchSize());

        if (staleJobs.isEmpty()) {
            return 0;
        }

        logger.warn("Watchdog: found {} stale transcoding job(s) (heartbeat before {})",
                staleJobs.size(), cutoff);

        int recovered = 0;
        for (TranscodingJob job : staleJobs) {
            if (dispatchesInFlight.containsKey(job.getId())) {
                logger.info("Watchdog: job id={} is being dispatched by this instance — left to its dispatcher",
                        job.getId());
                continue;
            }
            try {
                handleStaleJob(job);
                recovered++;
            } catch (Exception e) {
                logger.error("Watchdog: failed to recover job id={}, asset={}: {}",
                        job.getId(), job.getAssetId(), e.getMessage(), e);
            }
        }

        return recovered;
    }

    /**
     * Decides whether to retry or dead-letter a stale job.
     */
    void handleStaleJob(TranscodingJob job) {
        if (job.getRetryCount() < job.getMaxRetries()) {
            retryJob(job, "Stale heartbeat detected — worker presumed crashed");
        } else {
            killJob(job, "Max retries exhausted (" + job.getMaxRetries()
                    + ") — last status: " + job.getStatus());
        }
    }

    // ─── Retry ──────────────────────────────────────────────────

    /**
     * Resets a failed or stale job to PENDING so the dispatcher picks it up again.
     */
    void retryJob(TranscodingJob job, String reason) {
        TranscodingJobStatus previousStatus = job.getStatus();
        int attempt = job.getRetryCount() + 1;

        job.setStatus(TranscodingJobStatus.PENDING);
        job.setRetryCount(attempt);
        job.setErrorMessage(reason);
        job.setLastHeartbeat(null);
        job.setDispatchedAt(null);
        job.setProcessingStartedAt(null);

        jobRepository.save(job);

        logger.info("Watchdog: retrying job id={}, asset={}, attempt={}/{}, previous={}, reason={}",
                job.getId(), job.getAssetId(), attempt, job.getMaxRetries(),
                previousStatus, reason);
    }

    // ─── Dead-letter ────────────────────────────────────────────

    /**
     * Marks a job as DEAD — no more retries. The user must be notified.
     */
    void killJob(TranscodingJob job, String reason) {
        TranscodingJobStatus previousStatus = job.getStatus();

        job.setStatus(TranscodingJobStatus.DEAD);
        job.setErrorMessage(reason);
        job.setCompletedAt(LocalDateTime.now());

        jobRepository.save(job);

        // Surface the failure to the creator: mark the source asset FAILED so
        // the studio UI shows an actionable error instead of a silent stall.
        List<Asset> assets = assetRepository.findByTenantIdAndEntryId(
                job.getTenantId(), job.getEntryId());
        assets.stream()
                .filter(a -> a.getId().equals(job.getAssetId()))
                .findFirst()
                .filter(a -> a.getStatus() != AssetStatus.FAILED)
                .ifPresent(asset -> {
                    asset.setStatus(AssetStatus.FAILED);
                    assetRepository.save(asset);
                });

        logger.error("Watchdog: job DEAD — id={}, asset={}, entry={}, tenant={}, "
                        + "retries={}/{}, previous={}, reason={}",
                job.getId(), job.getAssetId(), job.getEntryId(), job.getTenantId(),
                job.getRetryCount(), job.getMaxRetries(),
                previousStatus, reason);
    }

    // ─── Accessors for config (used by other services) ──────────

    public int getMaxRetries() {
        return config.getMaxRetries();
    }

    /** Returns jobs in a given status (max 100). Used for monitoring. */
    public List<TranscodingJob> findByStatus(TranscodingJobStatus status) {
        return jobRepository.findAllByStatus(status, 100);
    }

    // ─── Batch operations (called by internal endpoints) ────────

    /**
     * Creates PENDING transcoding jobs for all published VIDEO entries
     * that don't already have an active or completed transcoding job.
     *
     * @param tenantId the tenant to operate on
     * @return number of jobs created
     */
    public int batchTranscodeExistingVideos(String tenantId) {
        List<Entry> videoEntries = entryRepository.findByTenantIdAndStatusAndType(
                tenantId, EntryStatus.PUBLISHED, EntryType.VIDEO);

        logger.info("Batch transcode: found {} published VIDEO entries for tenant={}",
                videoEntries.size(), tenantId);

        int created = 0;
        for (Entry entry : videoEntries) {
            // Skip if there's already an active job (PENDING/DISPATCHED/PROCESSING)
            if (jobRepository.findActiveByTenantIdAndEntryId(tenantId, entry.getId()).isPresent()) {
                logger.debug("Batch transcode: skipping entry={} — active job exists", entry.getId());
                continue;
            }

            // Skip if HLS is already ready (transcoded previously)
            if (entry.isHlsReady()) {
                logger.debug("Batch transcode: skipping entry={} — hlsReady=true", entry.getId());
                continue;
            }

            // Find the FULL asset — we need its r2Key as the transcoding source
            // Pre-pipeline videos have READY assets; new ones have UPLOADED
            var optAsset = assetRepository.findByTenantIdAndEntryIdAndKindAndStatus(
                    tenantId, entry.getId(), MediaKind.FULL, AssetStatus.UPLOADED);

            if (optAsset.isEmpty()) {
                optAsset = assetRepository.findByTenantIdAndEntryIdAndKindAndStatus(
                        tenantId, entry.getId(), MediaKind.FULL, AssetStatus.READY);
            }

            if (optAsset.isEmpty()) {
                logger.warn("Batch transcode: skipping entry={} — no FULL asset found", entry.getId());
                continue;
            }

            Asset asset = optAsset.get();

            TranscodingJob job = new TranscodingJob();
            job.setTenantId(tenantId);
            job.setEntryId(entry.getId());
            job.setAssetId(asset.getId());
            job.setSourceR2Key(asset.getR2Key());
            job.setStatus(TranscodingJobStatus.PENDING);
            job.setRetryCount(0);
            job.setMaxRetries(config.getMaxRetries());
            createJob(job);
            created++;
        }

        logger.info("Batch transcode: created {} new transcoding jobs for tenant={}",
                created, tenantId);
        return created;
    }

    /**
     * Finds the active (PENDING, DISPATCHED, PROCESSING) transcoding job of an
     * entry. Returns empty when the last job is terminal (COMPLETED, FAILED,
     * DEAD): use {@link #hasFailedTranscoding} to tell a failed encode apart.
     * Used by Creator Studio to show transcoding status.
     */
    public Optional<TranscodingJob> findLatestByTenantIdAndEntryId(String tenantId, String entryId) {
        // First try active (PENDING, DISPATCHED, PROCESSING)
        Optional<TranscodingJob> active = jobRepository.findActiveByTenantIdAndEntryId(tenantId, entryId);
        if (active.isPresent()) {
            return active;
        }
        // Fall back to any job for this entry (COMPLETED, FAILED, DEAD)
        // We don't have a direct query for this, but the watchdog/dispatch flow
        // ensures at most one non-terminal job per entry. For terminal jobs,
        // we can look up via the active query which returns empty — no terminal lookup needed
        // because the asset status (READY/FAILED) is the source of truth for terminal states.
        return Optional.empty();
    }

    /**
     * True when the most recent transcoding job of the entry ended without
     * output: {@code DEAD} (retries exhausted) or {@code FAILED}. A later job
     * for a replacement file supersedes an earlier failure.
     */
    public boolean hasFailedTranscoding(String tenantId, String entryId) {
        return jobRepository.findMostRecentByTenantIdAndEntryId(tenantId, entryId)
                .map(job -> job.getStatus() == TranscodingJobStatus.DEAD
                        || job.getStatus() == TranscodingJobStatus.FAILED)
                .orElse(false);
    }

    /** Whether the asset already has a transcoding job, in any status. */
    public boolean hasJobForAsset(String tenantId, String assetId) {
        return jobRepository.existsByTenantIdAndAssetId(tenantId, assetId);
    }

    // ─── Callback handlers (called by TranscodingCallbackController) ─

    /**
     * Marks a job as COMPLETED and transitions the asset to READY.
     * Also denormalizes server-side ffprobe metadata onto the Entry.
     *
     * @param jobId       the transcoding job ID
     * @param hlsR2Prefix the R2 prefix where HLS segments were written
     * @param durationSec video duration in seconds (from ffprobe, nullable)
     * @param widthPx     video width in pixels (from ffprobe, nullable)
     * @param heightPx    video height in pixels (from ffprobe, nullable)
     * @return the updated job, or empty if the job was not found
     */
    public Optional<TranscodingJob> completeJob(String tenantId, String jobId, String hlsR2Prefix,
                                                 Integer durationSec, Integer widthPx, Integer heightPx) {
        Optional<TranscodingJob> opt = jobRepository.findByTenantIdAndId(tenantId, jobId);
        if (opt.isEmpty()) {
            logger.warn("completeJob: job not found id={}", jobId);
            return Optional.empty();
        }

        TranscodingJob job = opt.get();

        // Idempotency: callbacks are retried by the worker on network errors.
        // A terminal job must not be re-processed.
        if (isTerminal(job.getStatus())) {
            logger.info("completeJob: ignoring callback for terminal job id={} (status={})",
                    jobId, job.getStatus());
            return Optional.of(job);
        }

        // Defence in depth: the worker controls the body of the callback,
        // so even with a valid shared secret it could submit an arbitrary
        // R2 prefix and pin a tenant's entry to another tenant's media.
        // Enforce the layout the worker is expected to produce
        // (`private/media/{tenantId}/{entryId}/hls`) and reject anything
        // else without mutating any state.
        String expectedPrefix = "private/media/" + job.getTenantId()
                + "/" + job.getEntryId() + "/hls";
        if (hlsR2Prefix == null || !hlsR2Prefix.equals(expectedPrefix)) {
            logger.error("completeJob: hlsR2Prefix mismatch — job={}, tenant={}, entry={}, "
                            + "expected={}, got={}",
                    jobId, job.getTenantId(), job.getEntryId(), expectedPrefix, hlsR2Prefix);
            return Optional.empty();
        }

        job.setStatus(TranscodingJobStatus.COMPLETED);
        job.setHlsR2Prefix(hlsR2Prefix);
        job.setCompletedAt(LocalDateTime.now());
        jobRepository.save(job);

        // Transition the asset to READY and save ffprobe metadata
        List<Asset> assets = assetRepository.findByTenantIdAndEntryId(
                job.getTenantId(), job.getEntryId());
        assets.stream()
                .filter(a -> a.getId().equals(job.getAssetId()))
                .findFirst()
                .ifPresentOrElse(
                        asset -> {
                            asset.setStatus(AssetStatus.READY);
                            if (durationSec != null && durationSec > 0) asset.setDurationSec(durationSec);
                            if (widthPx != null && widthPx > 0) asset.setWidthPx(widthPx);
                            if (heightPx != null && heightPx > 0) asset.setHeightPx(heightPx);
                            assetRepository.save(asset);
                            logger.info("completeJob: asset READY — job={}, asset={}, entry={}",
                                    jobId, asset.getId(), job.getEntryId());
                        },
                        () -> logger.error("completeJob: asset not found — job={}, assetId={}, entry={}",
                                jobId, job.getAssetId(), job.getEntryId())
                );

        // Denormalize ffprobe metadata + hlsReady onto the Entry for feed/player display
        entryRepository.findByTenantIdAndId(job.getTenantId(), job.getEntryId())
                .ifPresent(entry -> {
                    entry.setHlsReady(true);
                    entry.setHlsR2Prefix(hlsR2Prefix);
                    if (durationSec != null && durationSec > 0) entry.setDurationSec(durationSec);
                    entryRepository.save(entry);
                    logger.info("completeJob: set hlsReady=true, durationSec={} on entry={}",
                            durationSec, job.getEntryId());
                });

        logger.info("completeJob: job COMPLETED — id={}, hlsPrefix={}, entry={}, duration={}s, {}x{}",
                jobId, hlsR2Prefix, job.getEntryId(), durationSec, widthPx, heightPx);
        return Optional.of(job);
    }

    /**
     * Handles a FAILED callback from the worker.
     * If retries remain, resets to PENDING. Otherwise marks DEAD.
     *
     * @param jobId        the transcoding job ID
     * @param errorMessage error description from the worker
     * @return the updated job, or empty if the job was not found
     */
    public Optional<TranscodingJob> failJob(String tenantId, String jobId, String errorMessage) {
        Optional<TranscodingJob> opt = jobRepository.findByTenantIdAndId(tenantId, jobId);
        if (opt.isEmpty()) {
            logger.warn("failJob: job not found id={}", jobId);
            return Optional.empty();
        }

        TranscodingJob job = opt.get();

        if (isTerminal(job.getStatus())) {
            logger.info("failJob: ignoring callback for terminal job id={} (status={})",
                    jobId, job.getStatus());
            return Optional.of(job);
        }

        if (job.getRetryCount() < job.getMaxRetries()) {
            retryJob(job, errorMessage);
        } else {
            // Mark asset as FAILED so the user sees the error
            List<Asset> assets = assetRepository.findByTenantIdAndEntryId(
                    job.getTenantId(), job.getEntryId());
            assets.stream()
                    .filter(a -> a.getId().equals(job.getAssetId()))
                    .findFirst()
                    .ifPresent(asset -> {
                        asset.setStatus(AssetStatus.FAILED);
                        assetRepository.save(asset);
                    });

            killJob(job, errorMessage);
        }

        return Optional.of(job);
    }

    /** Terminal job states: late/duplicate callbacks must never mutate these. */
    private static boolean isTerminal(TranscodingJobStatus status) {
        return status == TranscodingJobStatus.COMPLETED
                || status == TranscodingJobStatus.DEAD;
    }

    /**
     * Fills missing durationSec on published VIDEO entries by copying from
     * the FULL asset (client-reported metadata). Useful for videos that were
     * uploaded with client metadata but whose Entry never got durationSec set.
     *
     * @return number of entries updated
     */
    public int batchFillMissingDuration(String tenantId) {
        List<Entry> entries = entryRepository.findByTenantIdAndStatusAndType(
                tenantId, EntryStatus.PUBLISHED, EntryType.VIDEO);

        int updated = 0;
        for (Entry entry : entries) {
            if (entry.getDurationSec() != null && entry.getDurationSec() > 0) {
                continue; // already has duration
            }

            // Look for a FULL asset with duration metadata
            var optAsset = assetRepository.findByTenantIdAndEntryIdAndKindAndStatus(
                    tenantId, entry.getId(), MediaKind.FULL, AssetStatus.READY);
            if (optAsset.isEmpty()) {
                optAsset = assetRepository.findByTenantIdAndEntryIdAndKindAndStatus(
                        tenantId, entry.getId(), MediaKind.FULL, AssetStatus.UPLOADED);
            }
            if (optAsset.isEmpty()) {
                continue;
            }

            Asset asset = optAsset.get();
            if (asset.getDurationSec() != null && asset.getDurationSec() > 0) {
                entry.setDurationSec(asset.getDurationSec());
                entryRepository.save(entry);
                updated++;
                logger.info("Batch metadata: set durationSec={} on entry={} from asset={}",
                        asset.getDurationSec(), entry.getId(), asset.getId());
            }
        }

        logger.info("Batch metadata: updated {} entries for tenant={}", updated, tenantId);
        return updated;
    }
}
