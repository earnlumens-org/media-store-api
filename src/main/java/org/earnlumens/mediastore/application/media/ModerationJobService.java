package org.earnlumens.mediastore.application.media;

import org.earnlumens.mediastore.domain.media.model.Asset;
import org.earnlumens.mediastore.domain.media.model.AssetStatus;
import org.earnlumens.mediastore.domain.media.model.CollectionStatus;
import org.earnlumens.mediastore.domain.media.model.Entry;
import org.earnlumens.mediastore.domain.media.model.EntryStatus;
import org.earnlumens.mediastore.domain.media.model.EntryType;
import org.earnlumens.mediastore.domain.media.model.MediaKind;
import org.earnlumens.mediastore.domain.media.model.ModerationDecision;
import org.earnlumens.mediastore.domain.media.model.ModerationJob;
import org.earnlumens.mediastore.domain.media.model.ModerationJobStatus;
import org.earnlumens.mediastore.domain.media.model.TranscodingJob;
import org.earnlumens.mediastore.domain.media.model.TranscodingJobStatus;
import org.earnlumens.mediastore.domain.media.port.ModerationDispatchPort;
import org.earnlumens.mediastore.domain.media.repository.AssetRepository;
import org.earnlumens.mediastore.domain.media.repository.CollectionRepository;
import org.earnlumens.mediastore.domain.media.repository.EntryRepository;
import org.earnlumens.mediastore.domain.media.repository.ModerationJobRepository;
import org.earnlumens.mediastore.infrastructure.config.ModerationConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Application service for managing content moderation job lifecycle.
 *
 * <p>On APPROVE → creates a TranscodingJob (for VIDEO) or transitions entry to APPROVED.
 * <p>On REJECT → transitions entry to REJECTED.
 * <p>On MANUAL_QUEUE → entry stays in IN_REVIEW for human review.
 */
@Service
public class ModerationJobService {

    private static final Logger logger = LoggerFactory.getLogger(ModerationJobService.class);

    private final ModerationJobRepository jobRepository;
    private final EntryRepository entryRepository;
    private final CollectionRepository collectionRepository;
    private final AssetRepository assetRepository;
    private final ModerationConfig config;
    private final ModerationDispatchPort dispatchPort;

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
    private final TranscodingJobService transcodingJobService;
    private final ThumbnailJobService thumbnailJobService;
    private final ContentVersionService contentVersionService;
    private final ContentModerationService contentModerationService;
    private final Executor dispatchExecutor;

    public ModerationJobService(ModerationJobRepository jobRepository,
                                 EntryRepository entryRepository,
                                 CollectionRepository collectionRepository,
                                 AssetRepository assetRepository,
                                 ModerationConfig config,
                                 ModerationDispatchPort dispatchPort,
                                 TranscodingJobService transcodingJobService,
                                 ThumbnailJobService thumbnailJobService,
                                 ContentVersionService contentVersionService,
                                 ContentModerationService contentModerationService,
                                 @Qualifier("moderationDispatchExecutor") Executor dispatchExecutor) {
        this.jobRepository = jobRepository;
        this.entryRepository = entryRepository;
        this.collectionRepository = collectionRepository;
        this.assetRepository = assetRepository;
        this.config = config;
        this.dispatchPort = dispatchPort;
        this.transcodingJobService = transcodingJobService;
        this.thumbnailJobService = thumbnailJobService;
        this.contentVersionService = contentVersionService;
        this.contentModerationService = contentModerationService;
        this.dispatchExecutor = dispatchExecutor;
    }

    // ─── Job creation (called by EntryUploadService) ───────────

    public ModerationJob createJob(ModerationJob job) {
        ModerationJob saved = jobRepository.save(job);
        logger.info("Created moderation job: id={}, entry={}, type={}, tenant={}",
                saved.getId(), saved.getEntryId(), saved.getEntryType(), saved.getTenantId());
        return saved;
    }

    // ─── Dispatch (called by ModerationDispatcher) ─────────────

    public int dispatchPendingJobs() {
        List<ModerationJob> pending = jobRepository.findAllByStatus(
                ModerationJobStatus.PENDING, config.getDispatchBatchSize());

        if (pending.isEmpty()) {
            return 0;
        }

        AtomicInteger dispatched = new AtomicInteger(0);

        CompletableFuture<?>[] futures = pending.stream()
                .map(job -> CompletableFuture.runAsync(() -> {
                    try {
                        if (dispatchJob(job)) {
                            dispatched.incrementAndGet();
                        }
                    } catch (Exception e) {
                        logger.error("Failed to dispatch moderation job id={}, entry={}: {}",
                                job.getId(), job.getEntryId(), e.getMessage(), e);
                    }
                }, dispatchExecutor))
                .toArray(CompletableFuture[]::new);

        CompletableFuture.allOf(futures).join();

        int count = dispatched.get();
        if (count > 0) {
            logger.info("Dispatched {}/{} pending moderation job(s)", count, pending.size());
        }
        return count;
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
    private boolean dispatchJob(ModerationJob pending) {
        dispatchesInFlight.merge(pending.getId(), 1, Integer::sum);
        try {
            return claimAndDispatch(pending);
        } finally {
            dispatchesInFlight.computeIfPresent(pending.getId(), (id, count) -> count > 1 ? count - 1 : null);
        }
    }

    private boolean claimAndDispatch(ModerationJob pending) {
        Optional<ModerationJob> claimed = jobRepository.claimForDispatch(
                pending.getTenantId(), pending.getId(), LocalDateTime.now());
        if (claimed.isEmpty()) {
            logger.info("Moderation job id={} is no longer PENDING — already claimed, not dispatching",
                    pending.getId());
            return false;
        }

        ModerationJob job = claimed.get();
        try {
            dispatchPort.dispatch(job);
        } catch (RuntimeException e) {
            releaseDispatchClaim(job);
            throw e;
        }
        confirmDispatch(job);

        logger.info("Moderation job dispatched: id={}, entry={}, type={}, tenant={}",
                job.getId(), job.getEntryId(), job.getEntryType(), job.getTenantId());
        return true;
    }

    /**
     * The worker has been started: its heartbeat timeout counts from now, not
     * from the claim. Never throws: the job is dispatched either way, and
     * without this write the worker just has less time to report in.
     */
    private void confirmDispatch(ModerationJob job) {
        try {
            if (!jobRepository.confirmDispatch(
                    job.getTenantId(), job.getId(), job.getDispatchedAt(), LocalDateTime.now())) {
                logger.info("Moderation job id={}: dispatched, and it no longer carried this claim when the "
                        + "dispatch returned — its worker has already reported in, or it was re-queued meanwhile",
                        job.getId());
            }
        } catch (RuntimeException e) {
            logger.warn("Moderation job id={}: dispatched, but the claim could not be confirmed ({}) — "
                    + "its heartbeat timeout counts from the claim", job.getId(), e.getMessage());
        }
    }

    /**
     * Gives back the claim of a job whose dispatch failed. Never throws: the
     * dispatch failure is the error to report. A claim that cannot be given
     * back leaves the job DISPATCHED with no worker; the watchdog recovers it
     * after the heartbeat timeout.
     */
    private void releaseDispatchClaim(ModerationJob job) {
        try {
            if (!jobRepository.releaseDispatchClaim(job.getTenantId(), job.getId(), job.getDispatchedAt())) {
                logger.warn("Moderation job id={}: dispatch failed and its claim was no longer held — left as is",
                        job.getId());
            }
        } catch (RuntimeException e) {
            logger.error("Moderation job id={}: dispatch failed and its claim could not be released ({}) — "
                            + "the watchdog recovers it after the heartbeat timeout",
                    job.getId(), e.getMessage());
        }
    }

    // ─── Heartbeat (called by ModerationCallbackController) ────

    public void heartbeat(String jobId, String tenantId) {
        Optional<ModerationJob> opt = jobRepository.findByTenantIdAndId(tenantId, jobId);
        if (opt.isEmpty()) {
            logger.warn("moderation heartbeat: job not found id={}", jobId);
            return;
        }

        ModerationJob job = opt.get();

        if (job.getStatus() == ModerationJobStatus.DISPATCHED) {
            job.setStatus(ModerationJobStatus.PROCESSING);
            job.setProcessingStartedAt(LocalDateTime.now());
            logger.info("moderation heartbeat: job {} transitioned DISPATCHED → PROCESSING", jobId);
        }

        job.setLastHeartbeat(LocalDateTime.now());
        jobRepository.save(job);
    }

    // ─── Stale-job recovery (called by Watchdog) ───────────────

    public int recoverStaleJobs() {
        LocalDateTime cutoff = LocalDateTime.now()
                .minusSeconds(config.getHeartbeatTimeoutSeconds());

        List<ModerationJob> staleJobs = jobRepository.findAllStaleJobs(
                cutoff, config.getStaleBatchSize());

        if (staleJobs.isEmpty()) {
            return 0;
        }

        logger.warn("Moderation watchdog: found {} stale job(s) (heartbeat before {})",
                staleJobs.size(), cutoff);

        int recovered = 0;
        for (ModerationJob job : staleJobs) {
            if (dispatchesInFlight.containsKey(job.getId())) {
                logger.info("Moderation watchdog: job id={} is being dispatched by this instance — left to its dispatcher",
                        job.getId());
                continue;
            }
            try {
                handleStaleJob(job);
                recovered++;
            } catch (Exception e) {
                logger.error("Moderation watchdog: failed to recover job id={}, entry={}: {}",
                        job.getId(), job.getEntryId(), e.getMessage(), e);
            }
        }

        return recovered;
    }

    void handleStaleJob(ModerationJob job) {
        if (!targetExists(job)) {
            // Orphan (rev. 19 anomaly): the entry/collection was deleted while
            // the job was in flight. Retrying would only re-dispatch work for
            // nothing; close it on the first sweep.
            killJob(job, "Moderated " + (job.getEntryType() == EntryType.COLLECTION ? "collection" : "entry")
                    + " no longer exists — orphan job closed by watchdog");
            return;
        }
        if (job.getRetryCount() < job.getMaxRetries()) {
            retryJob(job, "Stale heartbeat detected — worker presumed crashed");
        } else {
            killJob(job, "Max retries exhausted (" + job.getMaxRetries()
                    + ") — last status: " + job.getStatus());
        }
    }

    private boolean targetExists(ModerationJob job) {
        if (job.getEntryId() == null) return false;
        return job.getEntryType() == EntryType.COLLECTION
                ? collectionRepository.findByTenantIdAndId(job.getTenantId(), job.getEntryId()).isPresent()
                : entryRepository.findByTenantIdAndId(job.getTenantId(), job.getEntryId()).isPresent();
    }

    void retryJob(ModerationJob job, String reason) {
        ModerationJobStatus previousStatus = job.getStatus();
        int attempt = job.getRetryCount() + 1;

        job.setStatus(ModerationJobStatus.PENDING);
        job.setRetryCount(attempt);
        job.setErrorMessage(reason);
        job.setLastHeartbeat(null);
        job.setDispatchedAt(null);
        job.setProcessingStartedAt(null);

        jobRepository.save(job);

        logger.info("Moderation watchdog: retrying job id={}, entry={}, attempt={}/{}, previous={}, reason={}",
                job.getId(), job.getEntryId(), attempt, job.getMaxRetries(),
                previousStatus, reason);
    }

    void killJob(ModerationJob job, String reason) {
        ModerationJobStatus previousStatus = job.getStatus();

        job.setStatus(ModerationJobStatus.DEAD);
        job.setErrorMessage(reason);
        job.setCompletedAt(LocalDateTime.now());

        jobRepository.save(job);

        // Surface the failure to the creator: without this, the entry sits in
        // IN_REVIEW forever with no explanation. Moderators can re-trigger.
        if (job.getEntryType() != EntryType.COLLECTION) {
            entryRepository.findByTenantIdAndId(job.getTenantId(), job.getEntryId())
                    .ifPresent(entry -> {
                        entry.setModerationFeedback(
                                "Automated review could not be completed. "
                                + "Your content is awaiting manual review by a moderator.");
                        entryRepository.save(entry);
                    });
        } else {
            collectionRepository.findByTenantIdAndId(job.getTenantId(), job.getEntryId())
                    .ifPresent(collection -> {
                        collection.setModerationFeedback(
                                "Automated review could not be completed. "
                                + "Your collection is awaiting manual review by a moderator.");
                        collectionRepository.save(collection);
                    });
        }

        logger.error("Moderation watchdog: job DEAD — id={}, entry={}, tenant={}, "
                        + "retries={}/{}, previous={}, reason={}",
                job.getId(), job.getEntryId(), job.getTenantId(),
                job.getRetryCount(), job.getMaxRetries(),
                previousStatus, reason);
    }

    // ─── Accessors ──────────────────────────────────────────────

    public int getMaxRetries() {
        return config.getMaxRetries();
    }

    public Optional<ModerationJob> findActiveByTenantIdAndEntryId(String tenantId, String entryId) {
        return jobRepository.findActiveByTenantIdAndEntryId(tenantId, entryId);
    }

    /**
     * Cancels an active moderation job, marking it as FAILED.
     * Used when a new thumbnail/preview upload supersedes the existing job.
     */
    public void cancelJob(ModerationJob job, String reason) {
        ModerationJobStatus previousStatus = job.getStatus();
        job.setStatus(ModerationJobStatus.FAILED);
        job.setErrorMessage(reason);
        job.setCompletedAt(LocalDateTime.now());
        jobRepository.save(job);
        logger.info("Cancelled moderation job: id={}, entry={}, previous={}, reason={}",
                job.getId(), job.getEntryId(), previousStatus, reason);
    }

    public List<ModerationJob> findByStatus(ModerationJobStatus status) {
        return jobRepository.findAllByStatus(status, 100);
    }

    // ─── Callback handlers (called by ModerationCallbackController) ─

    /**
     * Marks a job as COMPLETED and acts on the moderation decision:
     * <ul>
     *   <li>APPROVE → entry transitions; for VIDEO, create TranscodingJob</li>
     *   <li>REJECT → entry marked REJECTED</li>
     *   <li>MANUAL_QUEUE → entry stays IN_REVIEW for human review</li>
     * </ul>
     */
    public Optional<ModerationJob> completeJob(String tenantId, String jobId,
                                                String decision, Double confidence,
                                                List<String> categoriesDetected,
                                                String reason, String step,
                                                String detectedLanguage) {
        Optional<ModerationJob> opt = jobRepository.findByTenantIdAndId(tenantId, jobId);
        if (opt.isEmpty()) {
            logger.warn("moderation completeJob: job not found id={}", jobId);
            return Optional.empty();
        }

        ModerationJob job = opt.get();

        // Idempotency / staleness: callbacks are retried by the worker, and a
        // job may have been cancelled (superseded by a new thumbnail/preview)
        // while the worker was still running. Never apply a decision from a
        // terminal or cancelled job — it would act on stale media.
        if (isTerminal(job)) {
            logger.info("moderation completeJob: ignoring callback for terminal/cancelled job id={} (status={})",
                    jobId, job.getStatus());
            return Optional.of(job);
        }
        // Atomic claim: two concurrent callbacks for the same job (worker
        // retry racing the original) must apply the decision exactly once.
        if (!jobRepository.claimCompletion(tenantId, jobId)) {
            logger.info("moderation completeJob: lost completion race for job id={} — duplicate callback ignored",
                    jobId);
            return jobRepository.findByTenantIdAndId(tenantId, jobId).or(() -> Optional.of(job));
        }

        ModerationDecision moderationDecision;
        try {
            moderationDecision = ModerationDecision.valueOf(decision);
        } catch (IllegalArgumentException e) {
            logger.warn("moderation completeJob: invalid decision '{}', defaulting to MANUAL_QUEUE", decision);
            moderationDecision = ModerationDecision.MANUAL_QUEUE;
        }

        job.setStatus(ModerationJobStatus.COMPLETED);
        job.setDecision(moderationDecision);
        job.setConfidence(confidence);
        job.setCategoriesDetected(categoriesDetected);
        job.setDecisionReason(reason);
        job.setDecidingStep(step);
        job.setDetectedLanguage(detectedLanguage);
        job.setCompletedAt(LocalDateTime.now());
        jobRepository.save(job);

        // Apply detected language to the entry/collection.
        // Source-of-truth rule: the moderation pipeline overrides the
        // user-declared default whenever it has a verdict. We skip on
        // REJECT (the entry will not be public anyway) and on null
        // (no signal — keep the user's default for human review). A
        // pending-version job never writes the live document (N9).
        if (detectedLanguage != null && !detectedLanguage.isBlank()
                && moderationDecision != ModerationDecision.REJECT
                && !job.isPendingVersionScope()) {
            applyDetectedLanguage(job, detectedLanguage);
        }

        // Act on the decision
        switch (moderationDecision) {
            case APPROVE -> handleApproval(job);
            case REJECT -> handleRejection(job);
            case MANUAL_QUEUE -> logger.info("moderation completeJob: job={} queued for manual review, reason={}",
                    jobId, reason);
        }

        logger.info("moderation completeJob: job COMPLETED — id={}, decision={}, confidence={}, "
                        + "categories={}, entry={}, step={}, detectedLanguage={}",
                jobId, moderationDecision, confidence, categoriesDetected,
                job.getEntryId(), step, detectedLanguage);
        return Optional.of(job);
    }

    /**
     * Writes the AI-detected content language onto the entry or collection.
     * Called from {@link #completeJob} for any non-REJECT verdict that
     * carries a detected language. This is the source-of-truth path — the
     * uploader's declared default is overwritten.
     */
    private void applyDetectedLanguage(ModerationJob job, String detectedLanguage) {
        if (job.getEntryType() == EntryType.COLLECTION) {
            collectionRepository.findByTenantIdAndId(job.getTenantId(), job.getEntryId())
                    .ifPresent(collection -> {
                        collection.setContentLanguage(detectedLanguage);
                        collectionRepository.save(collection);
                        logger.info("moderation: collection {} contentLanguage → {} (AI-detected)",
                                collection.getId(), detectedLanguage);
                    });
        } else {
            entryRepository.findByTenantIdAndId(job.getTenantId(), job.getEntryId())
                    .ifPresent(entry -> {
                        entry.setContentLanguage(detectedLanguage);
                        entryRepository.save(entry);
                        logger.info("moderation: entry {} contentLanguage → {} (AI-detected)",
                                entry.getId(), detectedLanguage);
                    });
        }
    }

    /**
     * On approval: transition entry to APPROVED and create a TranscodingJob for videos.
     * A {@link ModerationScope#PENDING_VERSION} job instead projects the
     * staged edit onto the published entry (N9); the status never changes.
     */
    private void handleApproval(ModerationJob job) {
        if (job.getEntryType() == EntryType.COLLECTION) {
            handleCollectionApproval(job);
            return;
        }
        if (job.isPendingVersionScope()) {
            entryRepository.findByTenantIdAndId(job.getTenantId(), job.getEntryId())
                    .ifPresent(entry -> {
                        if (!isSlotOf(entry, job)) {
                            logger.info("moderation: pending-version job {} no longer matches the slot of entry {} — ignored",
                                    job.getId(), entry.getId());
                            return;
                        }
                        contentVersionService.applyPendingVersion(job.getTenantId(), entry);
                    });
            return;
        }
        entryRepository.findByTenantIdAndId(job.getTenantId(), job.getEntryId())
                .ifPresent(entry -> {
                    if (entry.isBlocked()) {
                        // An automatic approval never lifts a moderation block (H3):
                        // reinstatement is an explicit moderator action.
                        logger.warn("moderation: entry {} approved by the pipeline but under block (case={}) — status left as is",
                                entry.getId(), entry.getModerationBlock().getCaseId());
                        return;
                    }
                    EntryStatus previous = entry.getStatus();
                    entry.setStatus(EntryStatus.APPROVED);
                    entry.getStatusHistory().add(
                            new org.earnlumens.mediastore.domain.media.model.StatusChangeRecord(
                                    previous, EntryStatus.APPROVED, "EarnLumens", job.getDecisionReason()));
                    entryRepository.save(entry);
                    logger.info("moderation: entry {} approved → status=APPROVED", entry.getId());

                    // Stamp the malware-scan timestamp on the FULL asset. Approval
                    // implies the ClamAV step in the worker cleared the file; this
                    // timestamp powers the "scanned on {date}" download disclaimer.
                    stampAssetScanned(job.getTenantId(), entry.getId());

                    // Run the shared post-approval media pipeline: deferred
                    // transcoding (VIDEO) + thumbnail/preview variant generation.
                    ensurePostApprovalMediaPipeline(job.getTenantId(), entry);
                });
    }

    /**
     * Runs the post-approval media pipeline for an entry:
     * <ul>
     *   <li>for VIDEO, creates the deferred TranscodingJob (HLS), and</li>
     *   <li>for any type, enqueues thumbnail + (when present) preview variant jobs.</li>
     * </ul>
     *
     * <p>Both steps are idempotent — {@code createTranscodingJobForEntry} skips
     * when a job already exists and {@code enqueueForEntry} skips when an active
     * job exists — so this is safe to invoke from both the AI auto-approval path
     * ({@link #handleApproval}) and the manual publish path
     * ({@code EntryUploadService.updateEntryStatus → PUBLISHED}). The latter is
     * essential because content that the AI sent to MANUAL_QUEUE and a human
     * moderator approved never passes through {@code handleApproval}, so without
     * this its thumbnails/HLS would never be generated.
     *
     * <p>Best-effort: a failure in either step never blocks the entry — the
     * original image is served as-is and transcoding is retried by the watchdog.
     */
    public void ensurePostApprovalMediaPipeline(String tenantId, Entry entry) {
        if (entry.getType() == EntryType.VIDEO) {
            try {
                createTranscodingJobForEntry(tenantId, entry);
            } catch (Exception e) {
                logger.warn("post-approval pipeline: failed to create transcoding job for entry={} — {}",
                        entry.getId(), e.getMessage());
            }
        }

        // Thumbnail processing runs for EVERY approved entry (any type),
        // for thumbnail and (when present) preview images.
        try {
            thumbnailJobService.enqueueForEntry(tenantId, entry);
        } catch (Exception e) {
            logger.warn("post-approval pipeline: failed to enqueue thumbnail jobs for entry={} — {}",
                    entry.getId(), e.getMessage());
        }
    }

    private void handleCollectionApproval(ModerationJob job) {
        collectionRepository.findByTenantIdAndId(job.getTenantId(), job.getEntryId())
                .ifPresent(collection -> {
                    collection.setStatus(CollectionStatus.PUBLISHED);
                    collection.setPublishedAt(java.time.LocalDateTime.now());
                    collectionRepository.save(collection);
                    logger.info("moderation: collection {} approved → status=PUBLISHED", collection.getId());

                    // Cover-thumbnail processing for the collection grid card.
                    try {
                        thumbnailJobService.enqueueForCollection(job.getTenantId(), collection);
                    } catch (Exception e) {
                        logger.warn("moderation: failed to enqueue cover thumbnail job for collection={} — {}",
                                collection.getId(), e.getMessage());
                    }
                });
    }

    /**
     * Records the malware-scan timestamp on the entry's FULL asset after a
     * successful moderation approval. Best-effort: a missing asset (e.g.
     * text-only RESOURCE entries) is simply skipped and never blocks approval.
     */
    private void stampAssetScanned(String tenantId, String entryId) {
        try {
            assetRepository.findByTenantIdAndEntryId(tenantId, entryId).stream()
                    .filter(a -> a.getKind() == MediaKind.FULL)
                    .findFirst()
                    .ifPresent(asset -> {
                        asset.setScannedAt(java.time.LocalDateTime.now());
                        assetRepository.save(asset);
                        logger.info("moderation: stamped scannedAt on FULL asset {} (entry={})",
                                asset.getId(), entryId);
                    });
        } catch (Exception e) {
            logger.warn("moderation: failed to stamp scannedAt for entry={} — {}", entryId, e.getMessage());
        }
    }

    /**
     * Creates a TranscodingJob for a moderation-approved VIDEO entry.
     * The existing transcoding dispatcher/watchdog pipeline picks it up.
     */
    private void createTranscodingJobForEntry(String tenantId, Entry entry) {
        // Check if there's already an active transcoding job
        if (transcodingJobService.findLatestByTenantIdAndEntryId(tenantId, entry.getId()).isPresent()) {
            logger.debug("moderation: skipping TranscodingJob creation — active job exists for entry={}",
                    entry.getId());
            return;
        }

        // Look up the FULL asset (still UPLOADED because transcoding was deferred)
        var optAsset = assetRepository.findByTenantIdAndEntryIdAndKindAndStatus(
                tenantId, entry.getId(), MediaKind.FULL, AssetStatus.UPLOADED);
        if (optAsset.isEmpty()) {
            logger.warn("moderation: no UPLOADED FULL asset found for VIDEO entry={}", entry.getId());
            return;
        }

        Asset asset = optAsset.get();
        // One job per file: a job that already ended for this asset (DEAD or
        // FAILED) is not silently re-enqueued by an approval or a publish.
        if (transcodingJobService.hasJobForAsset(tenantId, asset.getId())) {
            logger.warn("moderation: skipping TranscodingJob creation — asset={} of entry={} already has a job",
                    asset.getId(), entry.getId());
            return;
        }
        TranscodingJob job = new TranscodingJob();
        job.setTenantId(tenantId);
        job.setEntryId(entry.getId());
        job.setAssetId(asset.getId());
        job.setSourceR2Key(asset.getR2Key());
        job.setStatus(TranscodingJobStatus.PENDING);
        job.setRetryCount(0);
        job.setMaxRetries(transcodingJobService.getMaxRetries());
        transcodingJobService.createJob(job);
        logger.info("moderation: created TranscodingJob for approved VIDEO entry={}, asset={}",
                entry.getId(), asset.getId());
    }

    /**
     * Rejection with the scope inferred from the moderated object (S-05 / D-13):
     * <ul>
     *   <li>{@code PENDING_VERSION} → {@code CHANGES_REJECTED}: the slot is
     *       discarded, nothing visible changes, no dispute. If the classifier
     *       flagged an illegal / high-severity category, the live content gets
     *       a {@code PREVENTIVE} block until a human reviews it (R-21).</li>
     *   <li>{@code CONTENT} of an entry that was live → {@code CONTENT_TAKEDOWN}:
     *       status REJECTED plus block, case and disputes for its buyers.</li>
     *   <li>{@code CONTENT} never published → plain REJECTED, as before.</li>
     * </ul>
     */
    private void handleRejection(ModerationJob job) {
        if (job.getEntryType() == EntryType.COLLECTION) {
            handleCollectionRejection(job);
            return;
        }
        entryRepository.findByTenantIdAndId(job.getTenantId(), job.getEntryId())
                .ifPresent(entry -> {
                    if (job.isPendingVersionScope()) {
                        if (!isSlotOf(entry, job)) {
                            logger.info("moderation: pending-version job {} no longer matches the slot of entry {} — ignored",
                                    job.getId(), entry.getId());
                            return;
                        }
                        Entry saved = contentVersionService.rejectPendingVersion(
                                job.getTenantId(), entry, job.getDecisionReason());
                        if (hasHighSeverityCategory(job.getCategoriesDetected())) {
                            contentModerationService.preventiveBlockEntry(job.getTenantId(), saved,
                                    "Illegal or high-severity content detected in a pending edit: "
                                            + job.getDecisionReason(),
                                    ContentModerationService.SYSTEM_ACTOR);
                        }
                        return;
                    }

                    boolean wasLive = ContentAccessPolicy.isPubliclyVisible(entry.getStatus())
                            || ContentAccessPolicy.isPubliclyVisible(entry.getPreviousStatus());
                    EntryStatus previous = entry.getStatus();
                    entry.setStatus(EntryStatus.REJECTED);
                    entry.setModerationFeedback(job.getDecisionReason());
                    entry.getStatusHistory().add(
                            new org.earnlumens.mediastore.domain.media.model.StatusChangeRecord(
                                    previous, EntryStatus.REJECTED, "EarnLumens", job.getDecisionReason()));
                    entryRepository.save(entry);
                    logger.info("moderation: entry {} rejected — status=REJECTED, reason={}",
                            entry.getId(), job.getDecisionReason());

                    if (wasLive) {
                        contentModerationService.blockRejectedLiveEntry(job.getTenantId(), entry,
                                job.getDecisionReason(), ContentModerationService.SYSTEM_ACTOR);
                    }
                });
    }

    /** Categories the classifier may return that mean illegal / high-severity content (R-21). */
    static final java.util.Set<String> HIGH_SEVERITY_CATEGORIES = java.util.Set.of(
            "CSAM", "ILLEGAL", "SELF_HARM", "VIOLENCE", "EXTREME_VIOLENCE",
            "SCAM", "CRYPTO_SCAM", "PHISHING", "MALWARE", "DOXXING", "PERSONAL_INFO");

    static boolean hasHighSeverityCategory(List<String> categories) {
        return categories != null && categories.stream()
                .filter(c -> c != null)
                .map(c -> c.trim().toUpperCase())
                .anyMatch(HIGH_SEVERITY_CATEGORIES::contains);
    }

    /** A pending-version job acts only on the slot it was created for. */
    private static boolean isSlotOf(Entry entry, ModerationJob job) {
        return entry.getPendingVersion() != null
                && (entry.getPendingVersion().getModerationJobId() == null
                    || entry.getPendingVersion().getModerationJobId().equals(job.getId()));
    }

    private void handleCollectionRejection(ModerationJob job) {
        collectionRepository.findByTenantIdAndId(job.getTenantId(), job.getEntryId())
                .ifPresent(collection -> {
                    collection.setStatus(CollectionStatus.REJECTED);
                    collection.setModerationFeedback(job.getDecisionReason());
                    collectionRepository.save(collection);
                    logger.info("moderation: collection {} rejected — status=REJECTED, reason={}",
                            collection.getId(), job.getDecisionReason());
                });
    }

    /**
     * Handles a FAILED callback from the moderation worker.
     */
    public Optional<ModerationJob> failJob(String tenantId, String jobId, String errorMessage) {
        Optional<ModerationJob> opt = jobRepository.findByTenantIdAndId(tenantId, jobId);
        if (opt.isEmpty()) {
            logger.warn("moderation failJob: job not found id={}", jobId);
            return Optional.empty();
        }

        ModerationJob job = opt.get();

        if (isTerminal(job)) {
            logger.info("moderation failJob: ignoring callback for terminal/cancelled job id={} (status={})",
                    jobId, job.getStatus());
            return Optional.of(job);
        }

        if (job.getRetryCount() < job.getMaxRetries()) {
            retryJob(job, errorMessage);
        } else {
            killJob(job, errorMessage);
        }

        return Optional.of(job);
    }

    /**
     * Terminal (or cancelled) jobs must never be mutated by late callbacks.
     * A FAILED job with {@code completedAt} set was cancelled (superseded),
     * not transiently failed.
     */
    private static boolean isTerminal(ModerationJob job) {
        return job.getStatus() == ModerationJobStatus.COMPLETED
                || job.getStatus() == ModerationJobStatus.DEAD
                || (job.getStatus() == ModerationJobStatus.FAILED && job.getCompletedAt() != null);
    }
}
