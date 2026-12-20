package org.earnlumens.mediastore.application.media;

import org.earnlumens.mediastore.domain.media.model.Asset;
import org.earnlumens.mediastore.domain.media.model.AssetStatus;
import org.earnlumens.mediastore.domain.media.model.Entry;
import org.earnlumens.mediastore.domain.media.model.EntryStatus;
import org.earnlumens.mediastore.domain.media.model.EntryType;
import org.earnlumens.mediastore.domain.media.model.MediaKind;
import org.earnlumens.mediastore.domain.media.model.ModerationDecision;
import org.earnlumens.mediastore.domain.media.model.ModerationJob;
import org.earnlumens.mediastore.domain.media.model.ModerationJobStatus;
import org.earnlumens.mediastore.domain.media.model.TranscodingJobStatus;
import org.earnlumens.mediastore.domain.media.port.ModerationDispatchPort;
import org.earnlumens.mediastore.domain.media.repository.AssetRepository;
import org.earnlumens.mediastore.domain.media.repository.CollectionRepository;
import org.earnlumens.mediastore.domain.media.repository.EntryRepository;
import org.earnlumens.mediastore.domain.media.repository.ModerationJobRepository;
import org.earnlumens.mediastore.infrastructure.config.ModerationConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link ModerationJobService}.
 */
class ModerationJobServiceTest {

    private static final String TENANT = "earnlumens";

    private ModerationJobRepository jobRepository;
    private EntryRepository entryRepository;
    private CollectionRepository collectionRepository;
    private AssetRepository assetRepository;
    private ModerationConfig config;
    private ModerationDispatchPort dispatchPort;
    private TranscodingJobService transcodingJobService;
    private ThumbnailJobService thumbnailJobService;
    private ContentModerationService contentModerationService;
    private Executor dispatchExecutor;
    private ModerationJobService service;

    @BeforeEach
    void setUp() {
        jobRepository = mock(ModerationJobRepository.class);
        entryRepository = mock(EntryRepository.class);
        collectionRepository = mock(CollectionRepository.class);
        assetRepository = mock(AssetRepository.class);
        dispatchPort = mock(ModerationDispatchPort.class);
        transcodingJobService = mock(TranscodingJobService.class);
        thumbnailJobService = mock(ThumbnailJobService.class);
        contentModerationService = mock(ContentModerationService.class);
        dispatchExecutor = Executors.newFixedThreadPool(2);
        config = new ModerationConfig();
        config.setMaxRetries(2);
        config.setHeartbeatTimeoutSeconds(120);
        config.setStaleBatchSize(10);
        config.setDispatchBatchSize(5);
        service = new ModerationJobService(jobRepository, entryRepository, collectionRepository, assetRepository, config, dispatchPort, transcodingJobService, thumbnailJobService,
                new ContentVersionService(entryRepository, assetRepository, thumbnailJobService),
                contentModerationService, dispatchExecutor);

        when(jobRepository.save(any(ModerationJob.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        // Default: this caller wins the completion claim (L2 idempotency) and
        // the moderated entry still exists (L2 orphan handling).
        when(jobRepository.claimCompletion(anyString(), anyString())).thenReturn(true);
        when(entryRepository.findByTenantIdAndId(TENANT, "entry-1"))
                .thenReturn(Optional.of(testEntry(EntryType.VIDEO)));
    }

    private ModerationJob pendingJob() {
        ModerationJob job = new ModerationJob();
        job.setId("mod-1");
        job.setTenantId(TENANT);
        job.setEntryId("entry-1");
        job.setSourceR2Key("private/media/entry-1/full/video.mp4");
        job.setEntryType(EntryType.VIDEO);
        job.setEntryTitle("Finance 101");
        job.setStatus(ModerationJobStatus.PENDING);
        job.setRetryCount(0);
        job.setMaxRetries(2);
        return job;
    }

    private ModerationJob staleJob(ModerationJobStatus status, int retryCount, int maxRetries) {
        ModerationJob job = pendingJob();
        job.setStatus(status);
        job.setRetryCount(retryCount);
        job.setMaxRetries(maxRetries);
        job.setLastHeartbeat(LocalDateTime.now().minusMinutes(10));
        job.setDispatchedAt(LocalDateTime.now().minusMinutes(15));
        return job;
    }

    private Entry testEntry(EntryType type) {
        Entry entry = new Entry();
        entry.setId("entry-1");
        entry.setTenantId(TENANT);
        entry.setUserId("user-1");
        entry.setTitle("Finance 101");
        entry.setType(type);
        entry.setStatus(EntryStatus.IN_REVIEW);
        return entry;
    }

    // ─── createJob ──────────────────────────────────────────────

    @Nested
    class CreateJob {

        @Test
        void savesAndReturnsJob() {
            ModerationJob job = pendingJob();
            ModerationJob saved = service.createJob(job);

            assertNotNull(saved);
            assertEquals("mod-1", saved.getId());
            verify(jobRepository).save(job);
        }
    }

    // ─── dispatchPendingJobs ────────────────────────────────────

    @Nested
    class DispatchPendingJobs {

        private ModerationJob pending(String id) {
            ModerationJob job = pendingJob();
            job.setId(id);
            job.setLastHeartbeat(null);
            job.setDispatchedAt(null);
            return job;
        }

        /** The database grants the claim: the job comes back DISPATCHED, stamped with the claim's instant. */
        private void claimable(ModerationJob job) {
            when(jobRepository.claimForDispatch(eq(TENANT), eq(job.getId()), any()))
                    .thenAnswer(inv -> {
                        LocalDateTime claimedAt = inv.getArgument(2);
                        job.setStatus(ModerationJobStatus.DISPATCHED);
                        job.setDispatchedAt(claimedAt);
                        job.setLastHeartbeat(claimedAt);
                        return Optional.of(job);
                    });
        }

        private void queue(ModerationJob... jobs) {
            when(jobRepository.findAllByStatus(ModerationJobStatus.PENDING, 5)).thenReturn(List.of(jobs));
        }

        @Test
        void noPendingJobs_returnsZero() {
            when(jobRepository.findAllByStatus(ModerationJobStatus.PENDING, 5))
                    .thenReturn(Collections.emptyList());

            assertEquals(0, service.dispatchPendingJobs());
            verify(jobRepository, never()).claimForDispatch(any(), any(), any());
            verify(dispatchPort, never()).dispatch(any());
        }

        @Test
        void oneJob_isClaimedBeforeItIsDispatched_andConfirmedAfterwards() {
            ModerationJob job = pending("job-1");
            claimable(job);
            queue(job);
            when(jobRepository.confirmDispatch(any(), any(), any(), any())).thenReturn(true);

            assertEquals(1, service.dispatchPendingJobs());

            var order = inOrder(jobRepository, dispatchPort);
            order.verify(jobRepository).claimForDispatch(eq(TENANT), eq("job-1"), any());
            order.verify(dispatchPort).dispatch(job);
            order.verify(jobRepository).confirmDispatch(eq(TENANT), eq("job-1"), eq(job.getDispatchedAt()), any());
            assertEquals(ModerationJobStatus.DISPATCHED, job.getStatus());
            assertNotNull(job.getDispatchedAt());
            // No whole-document save after the dispatch that could fail and leave a
            // dispatched job PENDING: the only write is the conditional confirmation.
            verify(jobRepository, never()).save(any());
            verify(jobRepository, never()).releaseDispatchClaim(any(), any(), any());
        }

        @Test
        void confirmationCannotBeWritten_theJobStillCountsAsDispatched() {
            ModerationJob job = pending("job-1");
            claimable(job);
            queue(job);
            when(jobRepository.confirmDispatch(any(), any(), any(), any()))
                    .thenThrow(new DataAccessResourceFailureException("database unavailable"));

            assertEquals(1, service.dispatchPendingJobs());

            verify(dispatchPort).dispatch(job);
            verify(jobRepository, never()).releaseDispatchClaim(any(), any(), any());
            verify(jobRepository, never()).save(any());
        }

        /** A dispatch slower than the heartbeat timeout looks, to the watchdog, like a silent worker. */
        @Test
        void jobThisInstanceIsDispatching_isLeftAloneByItsWatchdog_andOnlyMeanwhile() {
            ModerationJob job = pending("job-1");
            claimable(job);
            queue(job);
            when(jobRepository.findAllStaleJobs(any(), anyInt())).thenReturn(List.of(job));
            int[] recoveredWhileInFlight = {-1};
            doAnswer(inv -> {
                recoveredWhileInFlight[0] = service.recoverStaleJobs();
                return null;
            }).when(dispatchPort).dispatch(job);

            assertEquals(1, service.dispatchPendingJobs());

            assertEquals(0, recoveredWhileInFlight[0]);
            verify(jobRepository, never()).save(any());

            // Once the dispatch is over the job is the watchdog's again.
            assertEquals(1, service.recoverStaleJobs());
            verify(jobRepository).save(job);
        }

        /** Two threads of this instance on the same job: the loser's return must not expose the winner's dispatch. */
        @Test
        void jobAlsoTriedByASecondThreadOfThisInstance_staysWithItsDispatcherUntilThatOneIsDone() throws Exception {
            ModerationJob job = pending("job-1");
            queue(job);
            when(jobRepository.findAllStaleJobs(any(), anyInt())).thenReturn(List.of(job));
            java.util.concurrent.atomic.AtomicInteger claims = new java.util.concurrent.atomic.AtomicInteger();
            when(jobRepository.claimForDispatch(eq(TENANT), eq("job-1"), any())).thenAnswer(inv -> {
                if (claims.incrementAndGet() > 1) {
                    return Optional.empty();
                }
                LocalDateTime claimedAt = inv.getArgument(2);
                job.setDispatchedAt(claimedAt);
                job.setLastHeartbeat(claimedAt);
                return Optional.of(job);
            });
            java.util.concurrent.CountDownLatch winnerIsDispatching = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch letTheWinnerFinish = new java.util.concurrent.CountDownLatch(1);
            doAnswer(inv -> {
                winnerIsDispatching.countDown();
                letTheWinnerFinish.await(20, java.util.concurrent.TimeUnit.SECONDS);
                return null;
            }).when(dispatchPort).dispatch(job);

            Thread winner = new Thread(() -> service.dispatchPendingJobs());
            winner.start();
            assertTrue(winnerIsDispatching.await(20, java.util.concurrent.TimeUnit.SECONDS));

            assertEquals(0, service.dispatchPendingJobs()); // the second thread: no claim, returns at once
            assertEquals(0, service.recoverStaleJobs());    // the winner's dispatch is still in flight
            verify(jobRepository, never()).save(any());

            letTheWinnerFinish.countDown();
            winner.join(20_000);
            assertEquals(1, service.recoverStaleJobs());
        }

        @Test
        void jobClaimedByAnotherDispatcher_isNotDispatched() {
            ModerationJob job = pending("job-taken");
            queue(job); // claimForDispatch answers empty: no longer PENDING

            assertEquals(0, service.dispatchPendingJobs());

            verify(dispatchPort, never()).dispatch(any());
            verify(jobRepository, never()).save(any());
            verify(jobRepository, never()).releaseDispatchClaim(any(), any(), any());
        }

        @Test
        void claimCannotBeWritten_theJobIsNotDispatched_andTheCycleGoesOn() {
            ModerationJob unclaimable = pending("job-db-down");
            ModerationJob ok = pending("job-ok");
            when(jobRepository.claimForDispatch(eq(TENANT), eq("job-db-down"), any()))
                    .thenThrow(new DataAccessResourceFailureException("database unavailable"));
            claimable(ok);
            queue(unclaimable, ok);

            assertEquals(1, service.dispatchPendingJobs());

            verify(dispatchPort, never()).dispatch(unclaimable);
            verify(dispatchPort).dispatch(ok);
        }

        @Test
        void dispatchFails_theClaimIsGivenBack_andTheCycleGoesOn() {
            ModerationJob failing = pending("job-fail");
            ModerationJob ok = pending("job-ok");
            claimable(failing);
            claimable(ok);
            queue(failing, ok);
            doThrow(new RuntimeException("Cloud Run unavailable")).when(dispatchPort).dispatch(failing);
            when(jobRepository.releaseDispatchClaim(any(), any(), any())).thenReturn(true);

            assertEquals(1, service.dispatchPendingJobs());

            verify(jobRepository).releaseDispatchClaim(TENANT, "job-fail", failing.getDispatchedAt());
            verify(jobRepository, never()).releaseDispatchClaim(any(), eq("job-ok"), any());
            verify(dispatchPort).dispatch(ok);
            verify(jobRepository, never()).save(any());
        }

        @Test
        void dispatchFails_andTheClaimCannotBeGivenBack_theCycleStillGoesOn() {
            ModerationJob failing = pending("job-fail");
            ModerationJob ok = pending("job-ok");
            claimable(failing);
            claimable(ok);
            queue(failing, ok);
            doThrow(new RuntimeException("Cloud Run unavailable")).when(dispatchPort).dispatch(failing);
            when(jobRepository.releaseDispatchClaim(any(), eq("job-fail"), any()))
                    .thenThrow(new DataAccessResourceFailureException("database unavailable"));

            assertEquals(1, service.dispatchPendingJobs());

            // Left DISPATCHED with no worker: the watchdog's case, not the dispatcher's.
            verify(dispatchPort).dispatch(ok);
            verify(jobRepository, never()).save(any());

            // And the watchdog does take it: the dispatch is no longer in flight.
            when(jobRepository.findAllStaleJobs(any(), anyInt())).thenReturn(List.of(failing));
            assertEquals(1, service.recoverStaleJobs());
            verify(jobRepository).save(failing);
        }

        @Test
        void multipleJobs_allDispatched() {
            ModerationJob first = pending("job-a");
            ModerationJob second = pending("job-b");
            claimable(first);
            claimable(second);
            queue(first, second);

            assertEquals(2, service.dispatchPendingJobs());

            verify(dispatchPort).dispatch(first);
            verify(dispatchPort).dispatch(second);
            verify(jobRepository, never()).save(any());
        }
    }

    // ─── heartbeat ──────────────────────────────────────────────

    @Nested
    class Heartbeat {

        @Test
        void firstHeartbeat_transitionsDispatchedToProcessing() {
            ModerationJob job = staleJob(ModerationJobStatus.DISPATCHED, 0, 2);
            when(jobRepository.findByTenantIdAndId(TENANT, "mod-1"))
                    .thenReturn(Optional.of(job));

            service.heartbeat("mod-1", TENANT);

            assertEquals(ModerationJobStatus.PROCESSING, job.getStatus());
            assertNotNull(job.getProcessingStartedAt());
            verify(jobRepository).save(job);
        }

        @Test
        void subsequentHeartbeat_updatesTimestamp() {
            ModerationJob job = staleJob(ModerationJobStatus.PROCESSING, 0, 2);
            LocalDateTime oldHeartbeat = job.getLastHeartbeat();
            when(jobRepository.findByTenantIdAndId(TENANT, "mod-1"))
                    .thenReturn(Optional.of(job));

            service.heartbeat("mod-1", TENANT);

            assertEquals(ModerationJobStatus.PROCESSING, job.getStatus());
            assertNotNull(job.getLastHeartbeat());
        }

        @Test
        void jobNotFound_noException() {
            when(jobRepository.findByTenantIdAndId(TENANT, "no-id"))
                    .thenReturn(Optional.empty());

            assertDoesNotThrow(() -> service.heartbeat("no-id", TENANT));
        }
    }

    // ─── recoverStaleJobs ──────────────────────────────────────

    @Nested
    class RecoverStaleJobs {

        @Test
        void noStaleJobs_returnsZero() {
            when(jobRepository.findAllStaleJobs(any(), anyInt()))
                    .thenReturn(Collections.emptyList());

            assertEquals(0, service.recoverStaleJobs());
            verify(jobRepository, never()).save(any());
        }

        @Test
        void staleJob_withinRetryLimit_isRetried() {
            ModerationJob job = staleJob(ModerationJobStatus.DISPATCHED, 0, 2);
            when(jobRepository.findAllStaleJobs(any(), anyInt()))
                    .thenReturn(List.of(job));

            int recovered = service.recoverStaleJobs();

            assertEquals(1, recovered);
            assertEquals(ModerationJobStatus.PENDING, job.getStatus());
            assertEquals(1, job.getRetryCount());
            assertNull(job.getLastHeartbeat());
            assertNull(job.getDispatchedAt());
            assertNull(job.getProcessingStartedAt());
        }

        @Test
        void staleJob_retriesExhausted_isMarkedDead() {
            ModerationJob job = staleJob(ModerationJobStatus.PROCESSING, 2, 2);
            when(jobRepository.findAllStaleJobs(any(), anyInt()))
                    .thenReturn(List.of(job));

            int recovered = service.recoverStaleJobs();

            assertEquals(1, recovered);
            assertEquals(ModerationJobStatus.DEAD, job.getStatus());
            assertNotNull(job.getCompletedAt());
            assertTrue(job.getErrorMessage().contains("Max retries exhausted"));
        }

        @Test
        void multipleStaleJobs_allProcessed() {
            ModerationJob retryable = staleJob(ModerationJobStatus.DISPATCHED, 0, 2);
            retryable.setId("mod-retry");
            ModerationJob dead = staleJob(ModerationJobStatus.PROCESSING, 2, 2);
            dead.setId("mod-dead");

            when(jobRepository.findAllStaleJobs(any(), anyInt()))
                    .thenReturn(List.of(retryable, dead));

            int recovered = service.recoverStaleJobs();

            assertEquals(2, recovered);
            assertEquals(ModerationJobStatus.PENDING, retryable.getStatus());
            assertEquals(ModerationJobStatus.DEAD, dead.getStatus());
        }

        // ── L2: orphan jobs (rev. 19 anomaly) ──

        @Test
        void staleJob_withoutHeartbeat_whoseEntryWasDeleted_isClosedNotRetried() {
            ModerationJob orphan = staleJob(ModerationJobStatus.PROCESSING, 0, 2);
            orphan.setLastHeartbeat(null);
            when(entryRepository.findByTenantIdAndId(TENANT, "entry-1")).thenReturn(Optional.empty());
            when(jobRepository.findAllStaleJobs(any(), anyInt())).thenReturn(List.of(orphan));

            int recovered = service.recoverStaleJobs();

            assertEquals(1, recovered);
            assertEquals(ModerationJobStatus.DEAD, orphan.getStatus());
            assertEquals(0, orphan.getRetryCount(), "an orphan is never re-dispatched");
            assertNotNull(orphan.getCompletedAt());
            assertTrue(orphan.getErrorMessage().contains("no longer exists"));
            verify(dispatchPort, never()).dispatch(any());
        }

        @Test
        void staleCollectionJob_whoseCollectionWasDeleted_isClosed() {
            ModerationJob orphan = staleJob(ModerationJobStatus.DISPATCHED, 0, 2);
            orphan.setEntryType(EntryType.COLLECTION);
            orphan.setEntryId("coll-1");
            when(collectionRepository.findByTenantIdAndId(TENANT, "coll-1")).thenReturn(Optional.empty());
            when(jobRepository.findAllStaleJobs(any(), anyInt())).thenReturn(List.of(orphan));

            service.recoverStaleJobs();

            assertEquals(ModerationJobStatus.DEAD, orphan.getStatus());
            assertTrue(orphan.getErrorMessage().contains("collection no longer exists"));
        }

        @Test
        void staleJob_whoseEntryStillExists_isRetriedAsBefore() {
            ModerationJob job = staleJob(ModerationJobStatus.PROCESSING, 0, 2);
            job.setLastHeartbeat(null);
            when(jobRepository.findAllStaleJobs(any(), anyInt())).thenReturn(List.of(job));

            service.recoverStaleJobs();

            assertEquals(ModerationJobStatus.PENDING, job.getStatus());
            assertEquals(1, job.getRetryCount());
        }
    }

    // ─── completeJob idempotency under concurrent callbacks (L2) ───

    @Nested
    class CompleteJobClaim {

        @Test
        void losingTheCompletionClaim_appliesNothing() {
            ModerationJob job = staleJob(ModerationJobStatus.PROCESSING, 0, 2);
            Entry entry = testEntry(EntryType.IMAGE);
            when(jobRepository.findByTenantIdAndId(TENANT, "mod-1")).thenReturn(Optional.of(job));
            when(entryRepository.findByTenantIdAndId(TENANT, "entry-1")).thenReturn(Optional.of(entry));
            when(jobRepository.claimCompletion(TENANT, "mod-1")).thenReturn(false);

            Optional<ModerationJob> result = service.completeJob(
                    TENANT, "mod-1", "APPROVE", 0.95,
                    List.of("NONE"), "Content approved", "GEMINI", null);

            assertTrue(result.isPresent());
            assertEquals(EntryStatus.IN_REVIEW, entry.getStatus(), "the duplicate callback must not touch the entry");
            verify(jobRepository, never()).save(any());
            verify(entryRepository, never()).save(any());
            verify(transcodingJobService, never()).createJob(any());
        }

        @Test
        void winningTheCompletionClaim_appliesTheDecisionOnce() {
            ModerationJob job = staleJob(ModerationJobStatus.PROCESSING, 0, 2);
            Entry entry = testEntry(EntryType.IMAGE);
            when(jobRepository.findByTenantIdAndId(TENANT, "mod-1")).thenReturn(Optional.of(job));
            when(entryRepository.findByTenantIdAndId(TENANT, "entry-1")).thenReturn(Optional.of(entry));
            when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));

            service.completeJob(TENANT, "mod-1", "APPROVE", 0.95, List.of("NONE"), "ok", "GEMINI", null);

            verify(jobRepository).claimCompletion(TENANT, "mod-1");
            assertEquals(EntryStatus.APPROVED, entry.getStatus());
        }
    }

    // ─── completeJob (APPROVE) ─────────────────────────────────

    @Nested
    class CompleteJobApprove {

        @Test
        void approve_completesJobAndApprovesEntry() {
            ModerationJob job = staleJob(ModerationJobStatus.PROCESSING, 0, 2);
            Entry entry = testEntry(EntryType.IMAGE);
            when(jobRepository.findByTenantIdAndId(TENANT, "mod-1")).thenReturn(Optional.of(job));
            when(entryRepository.findByTenantIdAndId(TENANT, "entry-1")).thenReturn(Optional.of(entry));
            when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));

            Optional<ModerationJob> result = service.completeJob(
                    TENANT, "mod-1", "APPROVE", 0.95,
                    List.of("NONE"), "Content approved", "GEMINI", null);

            assertTrue(result.isPresent());
            assertEquals(ModerationJobStatus.COMPLETED, result.get().getStatus());
            assertEquals(ModerationDecision.APPROVE, result.get().getDecision());
            assertEquals(0.95, result.get().getConfidence());
            assertEquals("GEMINI", result.get().getDecidingStep());
            assertNotNull(result.get().getCompletedAt());
            assertEquals(EntryStatus.APPROVED, entry.getStatus());
        }

        @Test
        void approve_video_createsTranscodingJob() {
            ModerationJob job = staleJob(ModerationJobStatus.PROCESSING, 0, 2);
            Entry entry = testEntry(EntryType.VIDEO);
            Asset fullAsset = new Asset();
            fullAsset.setId("asset-full-1");
            fullAsset.setR2Key("private/media/entry-1/full/video.mp4");

            when(jobRepository.findByTenantIdAndId(TENANT, "mod-1")).thenReturn(Optional.of(job));
            when(entryRepository.findByTenantIdAndId(TENANT, "entry-1")).thenReturn(Optional.of(entry));
            when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));
            when(transcodingJobService.findLatestByTenantIdAndEntryId(TENANT, "entry-1"))
                    .thenReturn(Optional.empty());
            when(assetRepository.findByTenantIdAndEntryIdAndKindAndStatus(
                    TENANT, "entry-1", MediaKind.FULL, AssetStatus.UPLOADED))
                    .thenReturn(Optional.of(fullAsset));
            when(transcodingJobService.getMaxRetries()).thenReturn(2);

            Optional<ModerationJob> result = service.completeJob(
                    TENANT, "mod-1", "APPROVE", 0.92,
                    List.of("NONE"), "Approved", "GEMINI", null);

            assertTrue(result.isPresent());
            assertEquals(EntryStatus.APPROVED, entry.getStatus());
            verify(transcodingJobService).createJob(argThat(tj ->
                    tj.getAssetId().equals("asset-full-1")
                    && tj.getSourceR2Key().equals("private/media/entry-1/full/video.mp4")
                    && tj.getStatus() == TranscodingJobStatus.PENDING));
        }
    }

    // ─── completeJob (REJECT) ──────────────────────────────────

    @Nested
    class CompleteJobReject {

        @Test
        void reject_completesJobAndRejectsEntry() {
            ModerationJob job = staleJob(ModerationJobStatus.PROCESSING, 0, 2);
            Entry entry = testEntry(EntryType.VIDEO);
            when(jobRepository.findByTenantIdAndId(TENANT, "mod-1")).thenReturn(Optional.of(job));
            when(entryRepository.findByTenantIdAndId(TENANT, "entry-1")).thenReturn(Optional.of(entry));
            when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));

            Optional<ModerationJob> result = service.completeJob(
                    TENANT, "mod-1", "REJECT", 0.98,
                    List.of("NSFW", "VIOLENCE"), "NSFW content detected", "NUDENET", null);

            assertTrue(result.isPresent());
            assertEquals(ModerationDecision.REJECT, result.get().getDecision());
            assertEquals(EntryStatus.REJECTED, entry.getStatus());
            assertEquals(List.of("NSFW", "VIOLENCE"), result.get().getCategoriesDetected());
        }
    }

    // ─── completeJob (MANUAL_QUEUE) ────────────────────────────

    @Nested
    class CompleteJobManualQueue {

        @Test
        void manualQueue_doesNotChangeEntryStatus() {
            ModerationJob job = staleJob(ModerationJobStatus.PROCESSING, 0, 2);
            when(jobRepository.findByTenantIdAndId(TENANT, "mod-1")).thenReturn(Optional.of(job));

            Optional<ModerationJob> result = service.completeJob(
                    TENANT, "mod-1", "MANUAL_QUEUE", 0.5,
                    List.of("MISLEADING_FINANCIAL"), "Uncertain", "GEMINI", null);

            assertTrue(result.isPresent());
            assertEquals(ModerationDecision.MANUAL_QUEUE, result.get().getDecision());
            // Entry should NOT be updated for manual queue
            verify(entryRepository, never()).save(any());
        }
    }

    // ─── completeJob (invalid decision) ────────────────────────

    @Nested
    class CompleteJobInvalidDecision {

        @Test
        void invalidDecision_defaultsToManualQueue() {
            ModerationJob job = staleJob(ModerationJobStatus.PROCESSING, 0, 2);
            when(jobRepository.findByTenantIdAndId(TENANT, "mod-1")).thenReturn(Optional.of(job));

            Optional<ModerationJob> result = service.completeJob(
                    TENANT, "mod-1", "BANANA", 0.5,
                    List.of(), "bug", "GEMINI", null);

            assertTrue(result.isPresent());
            assertEquals(ModerationDecision.MANUAL_QUEUE, result.get().getDecision());
        }
    }

    // ─── completeJob (not found) ───────────────────────────────

    @Test
    void completeJob_notFound_returnsEmpty() {
        when(jobRepository.findByTenantIdAndId(TENANT, "no-id")).thenReturn(Optional.empty());

        Optional<ModerationJob> result = service.completeJob(
                TENANT, "no-id", "APPROVE", 0.9, List.of(), "ok", "GEMINI", null);

        assertTrue(result.isEmpty());
    }

    // ─── failJob ────────────────────────────────────────────────

    @Nested
    class FailJob {

        @Test
        void withinRetryLimit_retriesJob() {
            ModerationJob job = staleJob(ModerationJobStatus.PROCESSING, 0, 2);
            when(jobRepository.findByTenantIdAndId(TENANT, "mod-1")).thenReturn(Optional.of(job));

            Optional<ModerationJob> result = service.failJob(TENANT, "mod-1", "NudeNet crashed");

            assertTrue(result.isPresent());
            assertEquals(ModerationJobStatus.PENDING, result.get().getStatus());
            assertEquals(1, result.get().getRetryCount());
        }

        @Test
        void retriesExhausted_killsJob() {
            ModerationJob job = staleJob(ModerationJobStatus.PROCESSING, 2, 2);
            when(jobRepository.findByTenantIdAndId(TENANT, "mod-1")).thenReturn(Optional.of(job));

            Optional<ModerationJob> result = service.failJob(TENANT, "mod-1", "Gemini timeout");

            assertTrue(result.isPresent());
            assertEquals(ModerationJobStatus.DEAD, result.get().getStatus());
        }

        @Test
        void jobNotFound_returnsEmpty() {
            when(jobRepository.findByTenantIdAndId(TENANT, "no-id")).thenReturn(Optional.empty());

            assertTrue(service.failJob(TENANT, "no-id", "err").isEmpty());
        }
    }

    // ─── Config accessor ────────────────────────────────────────

    @Test
    void getMaxRetries_returnsConfigValue() {
        assertEquals(2, service.getMaxRetries());
        config.setMaxRetries(5);
        assertEquals(5, service.getMaxRetries());
    }

    // ─── Scope-aware decisions (N9 / S-05 / D-13) ──────────────

    @Nested
    class ScopeInference {

        private Entry publishedWithPendingEdit() {
            Entry entry = testEntry(EntryType.IMAGE);
            entry.setStatus(EntryStatus.PUBLISHED);
            entry.setTitle("Approved title");
            var slot = new org.earnlumens.mediastore.domain.media.model.PendingVersion();
            slot.setTitle("Edited title");
            slot.setChangeSummary(new java.util.ArrayList<>(List.of("TITLE")));
            slot.setModerationJobId("mod-1");
            entry.setPendingVersion(slot);
            return entry;
        }

        private ModerationJob pendingVersionJob() {
            ModerationJob job = staleJob(ModerationJobStatus.PROCESSING, 0, 2);
            job.setScope(org.earnlumens.mediastore.domain.media.model.ModerationScope.PENDING_VERSION);
            return job;
        }

        @Test
        void approvePendingVersion_projectsSlotAndKeepsStatus() {
            ModerationJob job = pendingVersionJob();
            Entry entry = publishedWithPendingEdit();
            when(jobRepository.findByTenantIdAndId(TENANT, "mod-1")).thenReturn(Optional.of(job));
            when(entryRepository.findByTenantIdAndId(TENANT, "entry-1")).thenReturn(Optional.of(entry));
            when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));
            when(assetRepository.findByTenantIdAndEntryId(TENANT, "entry-1")).thenReturn(List.of());

            service.completeJob(TENANT, "mod-1", "APPROVE", 0.9, List.of("NONE"), "ok", "GEMINI", null);

            assertEquals(EntryStatus.PUBLISHED, entry.getStatus());
            assertEquals("Edited title", entry.getTitle());
            assertNull(entry.getPendingVersion());
            assertEquals(2, entry.currentVersionOrOne());
            // Content-scope side effects must not run for a pending edit
            verify(transcodingJobService, never()).createJob(any());
            verifyNoInteractions(contentModerationService);
        }

        @Test
        void rejectPendingVersion_changesNothingVisibleAndOpensNoDispute() {
            ModerationJob job = pendingVersionJob();
            Entry entry = publishedWithPendingEdit();
            when(jobRepository.findByTenantIdAndId(TENANT, "mod-1")).thenReturn(Optional.of(job));
            when(entryRepository.findByTenantIdAndId(TENANT, "entry-1")).thenReturn(Optional.of(entry));
            when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));

            service.completeJob(TENANT, "mod-1", "REJECT", 0.9, List.of("SPAM"), "Spammy title", "GEMINI", null);

            assertEquals(EntryStatus.PUBLISHED, entry.getStatus());
            assertEquals("Approved title", entry.getTitle());
            assertNull(entry.getPendingVersion());
            assertEquals("Spammy title", entry.getModerationFeedback());
            assertFalse(entry.isBlocked());
            verifyNoInteractions(contentModerationService);
        }

        @Test
        void rejectPendingVersion_withHighSeverityCategory_preventivelyBlocksLiveContent() {
            ModerationJob job = pendingVersionJob();
            Entry entry = publishedWithPendingEdit();
            when(jobRepository.findByTenantIdAndId(TENANT, "mod-1")).thenReturn(Optional.of(job));
            when(entryRepository.findByTenantIdAndId(TENANT, "entry-1")).thenReturn(Optional.of(entry));
            when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));

            service.completeJob(TENANT, "mod-1", "REJECT", 0.99, List.of("SCAM"), "Phishing link", "GEMINI", null);

            assertNull(entry.getPendingVersion());
            assertEquals("Approved title", entry.getTitle());
            verify(contentModerationService).preventiveBlockEntry(eq(TENANT), eq(entry), anyString(), eq("EarnLumens"));
        }

        @Test
        void pendingVersionJob_ignoredWhenSlotBelongsToANewerJob() {
            ModerationJob job = pendingVersionJob();
            Entry entry = publishedWithPendingEdit();
            entry.getPendingVersion().setModerationJobId("mod-2");
            when(jobRepository.findByTenantIdAndId(TENANT, "mod-1")).thenReturn(Optional.of(job));
            when(entryRepository.findByTenantIdAndId(TENANT, "entry-1")).thenReturn(Optional.of(entry));

            service.completeJob(TENANT, "mod-1", "APPROVE", 0.9, List.of("NONE"), "ok", "GEMINI", null);

            assertEquals("Approved title", entry.getTitle());
            assertNotNull(entry.getPendingVersion());
            verify(entryRepository, never()).save(any());
        }

        @Test
        void rejectLiveContentThatWasPublished_isATakedownWithBlock() {
            ModerationJob job = staleJob(ModerationJobStatus.PROCESSING, 0, 2);
            Entry entry = testEntry(EntryType.VIDEO);
            entry.setStatus(EntryStatus.IN_REVIEW);
            entry.setPreviousStatus(EntryStatus.PUBLISHED);
            when(jobRepository.findByTenantIdAndId(TENANT, "mod-1")).thenReturn(Optional.of(job));
            when(entryRepository.findByTenantIdAndId(TENANT, "entry-1")).thenReturn(Optional.of(entry));
            when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));

            service.completeJob(TENANT, "mod-1", "REJECT", 0.98, List.of("NSFW"), "NSFW", "NUDENET", null);

            assertEquals(EntryStatus.REJECTED, entry.getStatus());
            verify(contentModerationService).blockRejectedLiveEntry(eq(TENANT), eq(entry), eq("NSFW"), eq("EarnLumens"));
        }

        @Test
        void rejectFirstSubmission_isPlainRejectWithoutBlock() {
            ModerationJob job = staleJob(ModerationJobStatus.PROCESSING, 0, 2);
            Entry entry = testEntry(EntryType.VIDEO); // IN_REVIEW, never published
            when(jobRepository.findByTenantIdAndId(TENANT, "mod-1")).thenReturn(Optional.of(job));
            when(entryRepository.findByTenantIdAndId(TENANT, "entry-1")).thenReturn(Optional.of(entry));
            when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));

            service.completeJob(TENANT, "mod-1", "REJECT", 0.98, List.of("NSFW"), "NSFW", "NUDENET", null);

            assertEquals(EntryStatus.REJECTED, entry.getStatus());
            verifyNoInteractions(contentModerationService);
        }

        @Test
        void approveBlockedContent_neverLiftsTheBlock() {
            ModerationJob job = staleJob(ModerationJobStatus.PROCESSING, 0, 2);
            Entry entry = testEntry(EntryType.IMAGE);
            entry.setModerationBlock(new org.earnlumens.mediastore.domain.media.model.ModerationBlock(
                    "case", "illegal", "mod", java.time.LocalDateTime.now()));
            when(jobRepository.findByTenantIdAndId(TENANT, "mod-1")).thenReturn(Optional.of(job));
            when(entryRepository.findByTenantIdAndId(TENANT, "entry-1")).thenReturn(Optional.of(entry));

            service.completeJob(TENANT, "mod-1", "APPROVE", 0.9, List.of("NONE"), "ok", "GEMINI", null);

            assertEquals(EntryStatus.IN_REVIEW, entry.getStatus());
            assertTrue(entry.isBlocked());
            verify(entryRepository, never()).save(any());
        }

        @Test
        void highSeverityCategoryDetection() {
            assertTrue(ModerationJobService.hasHighSeverityCategory(List.of("nsfw", "scam")));
            assertTrue(ModerationJobService.hasHighSeverityCategory(List.of("SELF_HARM")));
            assertFalse(ModerationJobService.hasHighSeverityCategory(List.of("NSFW", "SPAM", "LOW_QUALITY")));
            assertFalse(ModerationJobService.hasHighSeverityCategory(null));
        }
    }
}
