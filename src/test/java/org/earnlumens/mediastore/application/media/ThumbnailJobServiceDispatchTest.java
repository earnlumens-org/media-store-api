package org.earnlumens.mediastore.application.media;

import org.earnlumens.mediastore.domain.media.model.ThumbnailJob;
import org.earnlumens.mediastore.domain.media.model.ThumbnailJobKind;
import org.earnlumens.mediastore.domain.media.model.ThumbnailJobStatus;
import org.earnlumens.mediastore.domain.media.port.ThumbnailDispatchPort;
import org.earnlumens.mediastore.domain.media.repository.CollectionRepository;
import org.earnlumens.mediastore.domain.media.repository.EntryRepository;
import org.earnlumens.mediastore.domain.media.repository.ThumbnailJobRepository;
import org.earnlumens.mediastore.infrastructure.config.ThumbnailConfig;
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
 * EL-CON-001 (I-26): the dispatch step of {@link ThumbnailJobService} with the
 * database and Cloud Run failing on demand. The behaviour against a real
 * database is in {@link JobDispatchClaimIntegrationTest}.
 */
class ThumbnailJobServiceDispatchTest {

    private static final String TENANT = "earnlumens";

    private ThumbnailJobRepository jobRepository;
    private ThumbnailDispatchPort dispatchPort;
    private ThumbnailJobService service;

    @BeforeEach
    void setUp() {
        jobRepository = mock(ThumbnailJobRepository.class);
        dispatchPort = mock(ThumbnailDispatchPort.class);
        ThumbnailConfig config = new ThumbnailConfig();
        config.setDispatchBatchSize(10);
        service = new ThumbnailJobService(jobRepository, mock(EntryRepository.class),
                mock(CollectionRepository.class), config, dispatchPort);
    }

    private ThumbnailJob pendingJob() {
        ThumbnailJob job = new ThumbnailJob();
        job.setTenantId(TENANT);
        job.setOwnerId("entry-1");
        job.setKind(ThumbnailJobKind.THUMBNAIL);
        job.setSourceR2Key("private/media/entry-1/thumbnail/source.png");
        job.setStatus(ThumbnailJobStatus.PENDING);
        job.setRetryCount(0);
        job.setMaxRetries(2);
        return job;
    }

    @Nested
    class DispatchPendingJobs {

        private ThumbnailJob pending(String id) {
            ThumbnailJob job = pendingJob();
            job.setId(id);
            job.setLastHeartbeat(null);
            job.setDispatchedAt(null);
            return job;
        }

        /** The database grants the claim: the job comes back DISPATCHED, stamped with the claim's instant. */
        private void claimable(ThumbnailJob job) {
            when(jobRepository.claimForDispatch(eq(TENANT), eq(job.getId()), any()))
                    .thenAnswer(inv -> {
                        LocalDateTime claimedAt = inv.getArgument(2);
                        job.setStatus(ThumbnailJobStatus.DISPATCHED);
                        job.setDispatchedAt(claimedAt);
                        job.setLastHeartbeat(claimedAt);
                        return Optional.of(job);
                    });
        }

        private void queue(ThumbnailJob... jobs) {
            when(jobRepository.findAllByStatus(ThumbnailJobStatus.PENDING, 10)).thenReturn(List.of(jobs));
        }

        @Test
        void noPendingJobs_returnsZero() {
            when(jobRepository.findAllByStatus(ThumbnailJobStatus.PENDING, 10))
                    .thenReturn(Collections.emptyList());

            assertEquals(0, service.dispatchPendingJobs());
            verify(jobRepository, never()).claimForDispatch(any(), any(), any());
            verify(dispatchPort, never()).dispatch(any());
        }

        @Test
        void oneJob_isClaimedBeforeItIsDispatched_andConfirmedAfterwards() {
            ThumbnailJob job = pending("job-1");
            claimable(job);
            queue(job);
            when(jobRepository.confirmDispatch(any(), any(), any(), any())).thenReturn(true);

            assertEquals(1, service.dispatchPendingJobs());

            var order = inOrder(jobRepository, dispatchPort);
            order.verify(jobRepository).claimForDispatch(eq(TENANT), eq("job-1"), any());
            order.verify(dispatchPort).dispatch(job);
            order.verify(jobRepository).confirmDispatch(eq(TENANT), eq("job-1"), eq(job.getDispatchedAt()), any());
            assertEquals(ThumbnailJobStatus.DISPATCHED, job.getStatus());
            assertNotNull(job.getDispatchedAt());
            // No whole-document save after the dispatch that could fail and leave a
            // dispatched job PENDING: the only write is the conditional confirmation.
            verify(jobRepository, never()).save(any());
            verify(jobRepository, never()).releaseDispatchClaim(any(), any(), any());
        }

        @Test
        void confirmationCannotBeWritten_theJobStillCountsAsDispatched() {
            ThumbnailJob job = pending("job-1");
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
            ThumbnailJob job = pending("job-1");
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
            ThumbnailJob job = pending("job-1");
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
            ThumbnailJob job = pending("job-taken");
            queue(job); // claimForDispatch answers empty: no longer PENDING

            assertEquals(0, service.dispatchPendingJobs());

            verify(dispatchPort, never()).dispatch(any());
            verify(jobRepository, never()).save(any());
            verify(jobRepository, never()).releaseDispatchClaim(any(), any(), any());
        }

        @Test
        void claimCannotBeWritten_theJobIsNotDispatched_andTheCycleGoesOn() {
            ThumbnailJob unclaimable = pending("job-db-down");
            ThumbnailJob ok = pending("job-ok");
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
            ThumbnailJob failing = pending("job-fail");
            ThumbnailJob ok = pending("job-ok");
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
            ThumbnailJob failing = pending("job-fail");
            ThumbnailJob ok = pending("job-ok");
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
            ThumbnailJob first = pending("job-a");
            ThumbnailJob second = pending("job-b");
            claimable(first);
            claimable(second);
            queue(first, second);

            assertEquals(2, service.dispatchPendingJobs());

            verify(dispatchPort).dispatch(first);
            verify(dispatchPort).dispatch(second);
            verify(jobRepository, never()).save(any());
        }
    }
}
