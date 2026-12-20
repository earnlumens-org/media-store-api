package org.earnlumens.mediastore.application.media;

import org.earnlumens.mediastore.domain.media.model.Asset;
import org.earnlumens.mediastore.domain.media.model.AssetStatus;
import org.earnlumens.mediastore.domain.media.model.TranscodingJob;
import org.earnlumens.mediastore.domain.media.model.TranscodingJobStatus;
import org.earnlumens.mediastore.domain.media.port.TranscodingDispatchPort;
import org.earnlumens.mediastore.domain.media.repository.AssetRepository;
import org.earnlumens.mediastore.domain.media.repository.EntryRepository;
import org.earnlumens.mediastore.domain.media.repository.TranscodingJobRepository;
import org.earnlumens.mediastore.infrastructure.config.TranscodingConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link TranscodingJobService}.
 */
class TranscodingJobServiceTest {

    private TranscodingJobRepository jobRepository;
    private AssetRepository assetRepository;
    private EntryRepository entryRepository;
    private TranscodingConfig config;
    private TranscodingDispatchPort dispatchPort;
    private TranscodingJobService service;

    @BeforeEach
    void setUp() {
        jobRepository = mock(TranscodingJobRepository.class);
        assetRepository = mock(AssetRepository.class);
        entryRepository = mock(EntryRepository.class);
        dispatchPort = mock(TranscodingDispatchPort.class);
        config = new TranscodingConfig();
        config.setMaxRetries(3);
        config.setHeartbeatTimeoutSeconds(120);
        config.setStaleBatchSize(50);
        config.setDispatchBatchSize(10);
        service = new TranscodingJobService(jobRepository, assetRepository, entryRepository, config, dispatchPort);

        // Default: save returns the same job
        when(jobRepository.save(any(TranscodingJob.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        when(assetRepository.save(any(Asset.class)))
                .thenAnswer(inv -> inv.getArgument(0));
    }

    private TranscodingJob staleJob(TranscodingJobStatus status, int retryCount, int maxRetries) {
        TranscodingJob job = new TranscodingJob();
        job.setId("job-1");
        job.setTenantId("earnlumens");
        job.setEntryId("entry-1");
        job.setAssetId("asset-1");
        job.setSourceR2Key("private/media/entry-1/full/video.mp4");
        job.setStatus(status);
        job.setRetryCount(retryCount);
        job.setMaxRetries(maxRetries);
        job.setLastHeartbeat(LocalDateTime.now().minusMinutes(10));
        job.setDispatchedAt(LocalDateTime.now().minusMinutes(15));
        return job;
    }

    // ─── recoverStaleJobs ──────────────────────────────────────

    @Nested
    class RecoverStaleJobs {

        @Test
        void noStaleJobs_returnsZero() {
            when(jobRepository.findAllStaleJobs(any(), anyInt()))
                    .thenReturn(Collections.emptyList());

            int recovered = service.recoverStaleJobs();

            assertEquals(0, recovered);
            verify(jobRepository, never()).save(any());
        }

        @Test
        void staleDispatchedJob_withinRetryLimit_isRetried() {
            TranscodingJob job = staleJob(TranscodingJobStatus.DISPATCHED, 0, 3);
            when(jobRepository.findAllStaleJobs(any(), anyInt()))
                    .thenReturn(List.of(job));

            int recovered = service.recoverStaleJobs();

            assertEquals(1, recovered);
            assertEquals(TranscodingJobStatus.PENDING, job.getStatus());
            assertEquals(1, job.getRetryCount());
            assertNull(job.getLastHeartbeat());
            assertNull(job.getDispatchedAt());
            assertNull(job.getProcessingStartedAt());
            assertNotNull(job.getErrorMessage());
            verify(jobRepository).save(job);
        }

        @Test
        void staleProcessingJob_withinRetryLimit_isRetried() {
            TranscodingJob job = staleJob(TranscodingJobStatus.PROCESSING, 1, 3);
            job.setProcessingStartedAt(LocalDateTime.now().minusMinutes(8));
            when(jobRepository.findAllStaleJobs(any(), anyInt()))
                    .thenReturn(List.of(job));

            int recovered = service.recoverStaleJobs();

            assertEquals(1, recovered);
            assertEquals(TranscodingJobStatus.PENDING, job.getStatus());
            assertEquals(2, job.getRetryCount());
        }

        @Test
        void staleJob_retriesExhausted_isMarkedDead() {
            TranscodingJob job = staleJob(TranscodingJobStatus.PROCESSING, 3, 3);
            when(jobRepository.findAllStaleJobs(any(), anyInt()))
                    .thenReturn(List.of(job));

            int recovered = service.recoverStaleJobs();

            assertEquals(1, recovered);
            assertEquals(TranscodingJobStatus.DEAD, job.getStatus());
            assertNotNull(job.getCompletedAt());
            assertTrue(job.getErrorMessage().contains("Max retries exhausted"));
            verify(jobRepository).save(job);
        }

        @Test
        void multipleStaleJobs_allProcessed() {
            TranscodingJob retryable = staleJob(TranscodingJobStatus.DISPATCHED, 0, 3);
            retryable.setId("job-retry");

            TranscodingJob dead = staleJob(TranscodingJobStatus.PROCESSING, 3, 3);
            dead.setId("job-dead");

            when(jobRepository.findAllStaleJobs(any(), anyInt()))
                    .thenReturn(List.of(retryable, dead));

            int recovered = service.recoverStaleJobs();

            assertEquals(2, recovered);
            assertEquals(TranscodingJobStatus.PENDING, retryable.getStatus());
            assertEquals(TranscodingJobStatus.DEAD, dead.getStatus());
            verify(jobRepository, times(2)).save(any());
        }

        @Test
        void exceptionOnOneJob_doesNotStopOthers() {
            TranscodingJob failing = staleJob(TranscodingJobStatus.DISPATCHED, 0, 3);
            failing.setId("job-fail");

            TranscodingJob healthy = staleJob(TranscodingJobStatus.DISPATCHED, 1, 3);
            healthy.setId("job-ok");

            when(jobRepository.findAllStaleJobs(any(), anyInt()))
                    .thenReturn(List.of(failing, healthy));

            // First save throws, second succeeds
            when(jobRepository.save(any()))
                    .thenThrow(new RuntimeException("DB timeout"))
                    .thenAnswer(inv -> inv.getArgument(0));

            int recovered = service.recoverStaleJobs();

            // Only the second one recovered successfully
            assertEquals(1, recovered);
        }
    }

    // ─── handleStaleJob ─────────────────────────────────────────

    @Nested
    class HandleStaleJob {

        @Test
        void retryCountBelowMax_retries() {
            TranscodingJob job = staleJob(TranscodingJobStatus.DISPATCHED, 2, 3);

            service.handleStaleJob(job);

            assertEquals(TranscodingJobStatus.PENDING, job.getStatus());
            assertEquals(3, job.getRetryCount());
        }

        @Test
        void retryCountEqualsMax_kills() {
            TranscodingJob job = staleJob(TranscodingJobStatus.PROCESSING, 3, 3);

            service.handleStaleJob(job);

            assertEquals(TranscodingJobStatus.DEAD, job.getStatus());
        }

        @Test
        void retryCountAboveMax_kills() {
            TranscodingJob job = staleJob(TranscodingJobStatus.PROCESSING, 5, 3);

            service.handleStaleJob(job);

            assertEquals(TranscodingJobStatus.DEAD, job.getStatus());
        }
    }

    // ─── retryJob ───────────────────────────────────────────────

    @Nested
    class RetryJob {

        @Test
        void resetsStatusToPendingAndIncrementsRetry() {
            TranscodingJob job = staleJob(TranscodingJobStatus.DISPATCHED, 1, 3);

            service.retryJob(job, "test reason");

            assertEquals(TranscodingJobStatus.PENDING, job.getStatus());
            assertEquals(2, job.getRetryCount());
            assertEquals("test reason", job.getErrorMessage());
            assertNull(job.getLastHeartbeat());
            assertNull(job.getDispatchedAt());
            assertNull(job.getProcessingStartedAt());
            verify(jobRepository).save(job);
        }

        @Test
        void preservesIdentifyingFields() {
            TranscodingJob job = staleJob(TranscodingJobStatus.PROCESSING, 0, 3);

            service.retryJob(job, "crashed");

            assertEquals("job-1", job.getId());
            assertEquals("earnlumens", job.getTenantId());
            assertEquals("entry-1", job.getEntryId());
            assertEquals("asset-1", job.getAssetId());
            assertEquals("private/media/entry-1/full/video.mp4", job.getSourceR2Key());
        }
    }

    // ─── killJob ────────────────────────────────────────────────

    @Nested
    class KillJob {

        @Test
        void setsStatusToDeadWithReason() {
            TranscodingJob job = staleJob(TranscodingJobStatus.PROCESSING, 3, 3);

            service.killJob(job, "too many failures");

            assertEquals(TranscodingJobStatus.DEAD, job.getStatus());
            assertEquals("too many failures", job.getErrorMessage());
            assertNotNull(job.getCompletedAt());
            verify(jobRepository).save(job);
        }

        @Test
        void doesNotResetRetryCount() {
            TranscodingJob job = staleJob(TranscodingJobStatus.DISPATCHED, 3, 3);

            service.killJob(job, "done");

            assertEquals(3, job.getRetryCount());
        }
    }

    // ─── Config accessor ────────────────────────────────────────

    @Test
    void getMaxRetries_returnsConfigValue() {
        assertEquals(3, service.getMaxRetries());

        config.setMaxRetries(5);
        assertEquals(5, service.getMaxRetries());
    }

    // ─── completeJob ────────────────────────────────────────────

    @Nested
    class CompleteJob {

        @Test
        void completesJobAndTransitionsAssetToReady() {
            TranscodingJob job = staleJob(TranscodingJobStatus.PROCESSING, 0, 3);
            Asset asset = testAsset("asset-1");
            when(jobRepository.findByTenantIdAndId("earnlumens", "job-1")).thenReturn(Optional.of(job));
            when(assetRepository.findByTenantIdAndEntryId("earnlumens", "entry-1"))
                    .thenReturn(List.of(asset));

            String prefix = "private/media/earnlumens/entry-1/hls";
            Optional<TranscodingJob> result = service.completeJob("earnlumens", "job-1", prefix, null, null, null);

            assertTrue(result.isPresent());
            assertEquals(TranscodingJobStatus.COMPLETED, result.get().getStatus());
            assertEquals(prefix, result.get().getHlsR2Prefix());
            assertNotNull(result.get().getCompletedAt());
            assertEquals(AssetStatus.READY, asset.getStatus());
            verify(assetRepository).save(asset);
        }

        @Test
        void jobNotFound_returnsEmpty() {
            when(jobRepository.findByTenantIdAndId("earnlumens", "no-job")).thenReturn(Optional.empty());

            Optional<TranscodingJob> result = service.completeJob("earnlumens", "no-job", "prefix/", null, null, null);

            assertTrue(result.isEmpty());
            verify(assetRepository, never()).save(any());
        }

        @Test
        void assetNotFound_stillCompletesJob() {
            TranscodingJob job = staleJob(TranscodingJobStatus.PROCESSING, 0, 3);
            when(jobRepository.findByTenantIdAndId("earnlumens", "job-1")).thenReturn(Optional.of(job));
            when(assetRepository.findByTenantIdAndEntryId("earnlumens", "entry-1"))
                    .thenReturn(Collections.emptyList());

            Optional<TranscodingJob> result = service.completeJob("earnlumens", "job-1",
                    "private/media/earnlumens/entry-1/hls", null, null, null);

            assertTrue(result.isPresent());
            assertEquals(TranscodingJobStatus.COMPLETED, result.get().getStatus());
            verify(assetRepository, never()).save(any());
        }

        @Test
        void rejectsCallbackWithMismatchedPrefix() {
            TranscodingJob job = staleJob(TranscodingJobStatus.PROCESSING, 0, 3);
            when(jobRepository.findByTenantIdAndId("earnlumens", "job-1")).thenReturn(Optional.of(job));

            // Caller tries to point this tenant's job at another tenant's prefix.
            Optional<TranscodingJob> result = service.completeJob("earnlumens", "job-1",
                    "private/media/other-tenant/entry-1/hls", null, null, null);

            assertTrue(result.isEmpty(), "completeJob must reject mismatched hlsR2Prefix");
            verify(jobRepository, never()).save(any());
            verify(assetRepository, never()).save(any());
        }
    }

    // ─── failJob ────────────────────────────────────────────────

    @Nested
    class FailJob {

        @Test
        void withinRetryLimit_retriesJob() {
            TranscodingJob job = staleJob(TranscodingJobStatus.PROCESSING, 1, 3);
            when(jobRepository.findByTenantIdAndId("earnlumens", "job-1")).thenReturn(Optional.of(job));

            Optional<TranscodingJob> result = service.failJob("earnlumens", "job-1", "FFmpeg segfault");

            assertTrue(result.isPresent());
            assertEquals(TranscodingJobStatus.PENDING, result.get().getStatus());
            assertEquals(2, result.get().getRetryCount());
            assertEquals("FFmpeg segfault", result.get().getErrorMessage());
            verify(assetRepository, never()).save(any());
        }

        @Test
        void retriesExhausted_killsJobAndFailsAsset() {
            TranscodingJob job = staleJob(TranscodingJobStatus.PROCESSING, 3, 3);
            Asset asset = testAsset("asset-1");
            when(jobRepository.findByTenantIdAndId("earnlumens", "job-1")).thenReturn(Optional.of(job));
            when(assetRepository.findByTenantIdAndEntryId("earnlumens", "entry-1"))
                    .thenReturn(List.of(asset));

            Optional<TranscodingJob> result = service.failJob("earnlumens", "job-1", "Unsupported codec");

            assertTrue(result.isPresent());
            assertEquals(TranscodingJobStatus.DEAD, result.get().getStatus());
            assertEquals(AssetStatus.FAILED, asset.getStatus());
            verify(assetRepository).save(asset);
        }

        @Test
        void jobNotFound_returnsEmpty() {
            when(jobRepository.findByTenantIdAndId("earnlumens", "no-job")).thenReturn(Optional.empty());

            Optional<TranscodingJob> result = service.failJob("earnlumens", "no-job", "error");

            assertTrue(result.isEmpty());
        }
    }

    // ─── dispatchPendingJobs ──────────────────────────────────

    @Nested
    class DispatchPendingJobs {

        private TranscodingJob pending(String id) {
            TranscodingJob job = staleJob(TranscodingJobStatus.PENDING, 0, 3);
            job.setId(id);
            job.setLastHeartbeat(null);
            job.setDispatchedAt(null);
            return job;
        }

        /** The database grants the claim: the job comes back DISPATCHED, stamped with the claim's instant. */
        private void claimable(TranscodingJob job) {
            when(jobRepository.claimForDispatch(eq("earnlumens"), eq(job.getId()), any()))
                    .thenAnswer(inv -> {
                        LocalDateTime claimedAt = inv.getArgument(2);
                        job.setStatus(TranscodingJobStatus.DISPATCHED);
                        job.setDispatchedAt(claimedAt);
                        job.setLastHeartbeat(claimedAt);
                        return Optional.of(job);
                    });
        }

        private void queue(TranscodingJob... jobs) {
            when(jobRepository.findAllByStatus(TranscodingJobStatus.PENDING, 10)).thenReturn(List.of(jobs));
        }

        @Test
        void noPendingJobs_returnsZero() {
            when(jobRepository.findAllByStatus(TranscodingJobStatus.PENDING, 10))
                    .thenReturn(Collections.emptyList());

            assertEquals(0, service.dispatchPendingJobs());
            verify(jobRepository, never()).claimForDispatch(any(), any(), any());
            verify(dispatchPort, never()).dispatch(any());
        }

        @Test
        void oneJob_isClaimedBeforeItIsDispatched_andConfirmedAfterwards() {
            TranscodingJob job = pending("job-1");
            claimable(job);
            queue(job);
            when(jobRepository.confirmDispatch(any(), any(), any(), any())).thenReturn(true);

            assertEquals(1, service.dispatchPendingJobs());

            var order = inOrder(jobRepository, dispatchPort);
            order.verify(jobRepository).claimForDispatch(eq("earnlumens"), eq("job-1"), any());
            order.verify(dispatchPort).dispatch(job);
            order.verify(jobRepository).confirmDispatch(eq("earnlumens"), eq("job-1"), eq(job.getDispatchedAt()), any());
            assertEquals(TranscodingJobStatus.DISPATCHED, job.getStatus());
            assertNotNull(job.getDispatchedAt());
            // No whole-document save after the dispatch that could fail and leave a
            // dispatched job PENDING: the only write is the conditional confirmation.
            verify(jobRepository, never()).save(any());
            verify(jobRepository, never()).releaseDispatchClaim(any(), any(), any());
        }

        @Test
        void confirmationCannotBeWritten_theJobStillCountsAsDispatched() {
            TranscodingJob job = pending("job-1");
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
            TranscodingJob job = pending("job-1");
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
            TranscodingJob job = pending("job-1");
            queue(job);
            when(jobRepository.findAllStaleJobs(any(), anyInt())).thenReturn(List.of(job));
            java.util.concurrent.atomic.AtomicInteger claims = new java.util.concurrent.atomic.AtomicInteger();
            when(jobRepository.claimForDispatch(eq("earnlumens"), eq("job-1"), any())).thenAnswer(inv -> {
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
            TranscodingJob job = pending("job-taken");
            queue(job); // claimForDispatch answers empty: no longer PENDING

            assertEquals(0, service.dispatchPendingJobs());

            verify(dispatchPort, never()).dispatch(any());
            verify(jobRepository, never()).save(any());
            verify(jobRepository, never()).releaseDispatchClaim(any(), any(), any());
        }

        @Test
        void claimCannotBeWritten_theJobIsNotDispatched_andTheCycleGoesOn() {
            TranscodingJob unclaimable = pending("job-db-down");
            TranscodingJob ok = pending("job-ok");
            when(jobRepository.claimForDispatch(eq("earnlumens"), eq("job-db-down"), any()))
                    .thenThrow(new DataAccessResourceFailureException("database unavailable"));
            claimable(ok);
            queue(unclaimable, ok);

            assertEquals(1, service.dispatchPendingJobs());

            verify(dispatchPort, never()).dispatch(unclaimable);
            verify(dispatchPort).dispatch(ok);
        }

        @Test
        void dispatchFails_theClaimIsGivenBack_andTheCycleGoesOn() {
            TranscodingJob failing = pending("job-fail");
            TranscodingJob ok = pending("job-ok");
            claimable(failing);
            claimable(ok);
            queue(failing, ok);
            doThrow(new RuntimeException("Cloud Run unavailable")).when(dispatchPort).dispatch(failing);
            when(jobRepository.releaseDispatchClaim(any(), any(), any())).thenReturn(true);

            assertEquals(1, service.dispatchPendingJobs());

            verify(jobRepository).releaseDispatchClaim("earnlumens", "job-fail", failing.getDispatchedAt());
            verify(jobRepository, never()).releaseDispatchClaim(any(), eq("job-ok"), any());
            verify(dispatchPort).dispatch(ok);
            verify(jobRepository, never()).save(any());
        }

        @Test
        void dispatchFails_andTheClaimCannotBeGivenBack_theCycleStillGoesOn() {
            TranscodingJob failing = pending("job-fail");
            TranscodingJob ok = pending("job-ok");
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
            TranscodingJob first = pending("job-a");
            TranscodingJob second = pending("job-b");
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
        void dispatchedJob_transitionsToProcessing() {
            TranscodingJob job = staleJob(TranscodingJobStatus.DISPATCHED, 0, 3);
            when(jobRepository.findByTenantIdAndId("earnlumens", "job-1")).thenReturn(Optional.of(job));

            service.heartbeat("job-1", "earnlumens");

            assertEquals(TranscodingJobStatus.PROCESSING, job.getStatus());
            assertNotNull(job.getProcessingStartedAt());
            assertNotNull(job.getLastHeartbeat());
            verify(jobRepository).save(job);
        }

        @Test
        void processingJob_updatesHeartbeatOnly() {
            TranscodingJob job = staleJob(TranscodingJobStatus.PROCESSING, 0, 3);
            job.setProcessingStartedAt(LocalDateTime.now().minusMinutes(5));
            LocalDateTime oldProcessingStart = job.getProcessingStartedAt();
            when(jobRepository.findByTenantIdAndId("earnlumens", "job-1")).thenReturn(Optional.of(job));

            service.heartbeat("job-1", "earnlumens");

            assertEquals(TranscodingJobStatus.PROCESSING, job.getStatus());
            assertEquals(oldProcessingStart, job.getProcessingStartedAt());
            assertNotNull(job.getLastHeartbeat());
            verify(jobRepository).save(job);
        }

        @Test
        void unknownJob_noErrorNoSave() {
            when(jobRepository.findByTenantIdAndId("earnlumens", "no-such-job")).thenReturn(Optional.empty());

            service.heartbeat("no-such-job", "earnlumens");

            verify(jobRepository, never()).save(any());
        }
    }

    // ─── Helper ─────────────────────────────────────────────────

    private Asset testAsset(String assetId) {
        Asset a = new Asset();
        a.setId(assetId);
        a.setTenantId("earnlumens");
        a.setEntryId("entry-1");
        a.setStatus(AssetStatus.UPLOADED);
        return a;
    }
}
