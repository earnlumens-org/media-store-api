package org.earnlumens.mediastore.application.media;

import org.bson.Document;
import org.bson.types.ObjectId;
import org.earnlumens.mediastore.application.media.JobDispatchClaimIntegrationTest.Kind;
import org.earnlumens.mediastore.application.media.JobDispatchClaimIntegrationTest.Workers;
import org.earnlumens.mediastore.domain.media.model.Entry;
import org.earnlumens.mediastore.domain.media.model.EntryStatus;
import org.earnlumens.mediastore.domain.media.model.EntryType;
import org.earnlumens.mediastore.domain.media.model.MediaVisibility;
import org.earnlumens.mediastore.domain.media.model.ModerationJob;
import org.earnlumens.mediastore.domain.media.model.ModerationJobStatus;
import org.earnlumens.mediastore.domain.media.model.ThumbnailJob;
import org.earnlumens.mediastore.domain.media.model.ThumbnailJobKind;
import org.earnlumens.mediastore.domain.media.model.ThumbnailJobStatus;
import org.earnlumens.mediastore.domain.media.model.TranscodingJob;
import org.earnlumens.mediastore.domain.media.model.TranscodingJobStatus;
import org.earnlumens.mediastore.domain.media.repository.EntryRepository;
import org.earnlumens.mediastore.domain.media.repository.ModerationJobRepository;
import org.earnlumens.mediastore.domain.media.repository.ThumbnailJobRepository;
import org.earnlumens.mediastore.domain.media.repository.TranscodingJobRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * EL-CON-001 (I-26): a dispatch that takes longer than the heartbeat timeout.
 *
 * <p>In production the service has no CPU outside requests (EL-RES-002), so
 * a dispatch cycle can stall for minutes at any point, on a single instance.
 * The claim marks the job DISPATCHED before the worker is started; the
 * watchdog of that same instance must not take the job for a silent worker
 * while its dispatch is still in flight, nor right after it returns. Either
 * would re-queue a job whose worker has just been started, and the next cycle
 * would start a second one.
 *
 * <p>Same set-up as {@link JobDispatchClaimIntegrationTest}: full application
 * context against an ephemeral mongod, only the Cloud Run ports stood in.
 * The heartbeat timeout is one second and time really passes.
 */
@SpringBootTest(properties = {
        "mediastore.transcoding.heartbeat-timeout-seconds=1",
        "mediastore.moderation.heartbeat-timeout-seconds=1",
        "mediastore.thumbnail.heartbeat-timeout-seconds=1"})
@ActiveProfiles("test")
@Import(JobDispatchClaimIntegrationTest.CloudRunBoundary.class)
class JobDispatchStallIntegrationTest {

    private static final String TENANT = "earnlumens";
    private static final long LONGER_THAN_THE_HEARTBEAT_TIMEOUT_MS = 1_400;

    @Autowired private Workers workers;
    @Autowired private MongoTemplate mongoTemplate;
    @Autowired private EntryRepository entryRepository;
    @Autowired private TranscodingJobRepository transcodingJobs;
    @Autowired private ModerationJobRepository moderationJobs;
    @Autowired private ThumbnailJobRepository thumbnailJobs;
    @Autowired private TranscodingJobService transcodingService;
    @Autowired private ModerationJobService moderationService;
    @Autowired private ThumbnailJobService thumbnailService;

    @BeforeEach
    void emptyQueues() {
        workers.reset();
        for (Kind kind : Kind.values()) {
            mongoTemplate.getCollection(kind.collection).deleteMany(new Document());
        }
    }

    /** The cycle stalls before the worker is started, and the watchdog runs before it resumes. */
    @ParameterizedTest(name = "stall before the worker is started, watchdog runs meanwhile · {0}")
    @EnumSource(Kind.class)
    void dispatchStallsLongerThanTheHeartbeatTimeout_theWatchdogLeavesTheJobToItsDispatcher(Kind kind) throws Exception {
        String job = pendingJob(kind);
        CountDownLatch stalled = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        workers.whileStarting = id -> {
            stalled.countDown();
            await(resume);
        };

        AtomicInteger dispatchedByTheStalledCycle = new AtomicInteger(-1);
        Thread cycle = new Thread(() -> dispatchedByTheStalledCycle.set(dispatchCycle(kind)));
        cycle.start();
        assertThat(stalled.await(20, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(LONGER_THAN_THE_HEARTBEAT_TIMEOUT_MS);

        assertThat(watchdogCycle(kind)).as("jobs the watchdog re-queued during the stall").isZero();

        resume.countDown();
        cycle.join(20_000);
        workers.whileStarting = id -> { };
        assertThat(dispatchedByTheStalledCycle.get()).isEqualTo(1);

        assertThat(watchdogCycle(kind)).as("jobs the watchdog re-queued right after the dispatch").isZero();
        assertThat(dispatchCycle(kind)).as("jobs dispatched by the next cycle").isZero();
        assertThat(workers.startsOf(job)).as("workers started for the job").isEqualTo(1);
        Document stored = stored(kind, job);
        assertThat(stored.getString("status")).isEqualTo("DISPATCHED");
        assertThat(stored.getInteger("retryCount")).isZero();
    }

    /** Starting the worker takes longer than the heartbeat timeout, and the watchdog runs right after. */
    @ParameterizedTest(name = "dispatch returns late, the worker still has the whole timeout · {0}")
    @EnumSource(Kind.class)
    void dispatchReturnsAfterTheHeartbeatTimeout_theWorkerStillHasTheWholeTimeoutToReportIn(Kind kind) {
        String job = pendingJob(kind);
        workers.startTakesMs = LONGER_THAN_THE_HEARTBEAT_TIMEOUT_MS;

        assertThat(dispatchCycle(kind)).isEqualTo(1);
        workers.startTakesMs = 0;

        assertThat(watchdogCycle(kind)).as("jobs the watchdog re-queued right after the dispatch").isZero();
        assertThat(dispatchCycle(kind)).as("jobs dispatched by the next cycle").isZero();
        assertThat(workers.startsOf(job)).as("workers started for the job").isEqualTo(1);
        Document stored = stored(kind, job);
        assertThat(stored.getString("status")).isEqualTo("DISPATCHED");
        assertThat(stored.getInteger("retryCount")).isZero();
    }

    // ── The three job kinds behind one vocabulary ──

    private String pendingJob(Kind kind) {
        String unique = UUID.randomUUID().toString();
        switch (kind) {
            case TRANSCODING -> {
                TranscodingJob job = new TranscodingJob();
                job.setTenantId(TENANT);
                job.setEntryId("i26-entry-" + unique);
                job.setAssetId("i26-asset-" + unique);
                job.setSourceR2Key("private/media/i26/" + unique + "/full/video.mp4");
                job.setStatus(TranscodingJobStatus.PENDING);
                job.setMaxRetries(3);
                return transcodingJobs.save(job).getId();
            }
            case MODERATION -> {
                Entry entry = new Entry();
                entry.setTenantId(TENANT);
                entry.setUserId("i26-creator");
                entry.setTitle("I-26 " + unique);
                entry.setType(EntryType.IMAGE);
                entry.setStatus(EntryStatus.IN_REVIEW);
                entry.setVisibility(MediaVisibility.PUBLIC);
                ModerationJob job = new ModerationJob();
                job.setTenantId(TENANT);
                job.setEntryId(entryRepository.save(entry).getId());
                job.setEntryType(EntryType.IMAGE);
                job.setEntryTitle(entry.getTitle());
                job.setStatus(ModerationJobStatus.PENDING);
                job.setMaxRetries(3);
                return moderationJobs.save(job).getId();
            }
            default -> {
                ThumbnailJob job = new ThumbnailJob();
                job.setTenantId(TENANT);
                job.setOwnerId("i26-owner-" + unique);
                job.setKind(ThumbnailJobKind.THUMBNAIL);
                job.setSourceR2Key("private/media/i26/" + unique + "/thumbnail/source.png");
                job.setStatus(ThumbnailJobStatus.PENDING);
                job.setMaxRetries(2);
                return thumbnailJobs.save(job).getId();
            }
        }
    }

    private int dispatchCycle(Kind kind) {
        return switch (kind) {
            case TRANSCODING -> transcodingService.dispatchPendingJobs();
            case MODERATION -> moderationService.dispatchPendingJobs();
            case THUMBNAIL -> thumbnailService.dispatchPendingJobs();
        };
    }

    private int watchdogCycle(Kind kind) {
        return switch (kind) {
            case TRANSCODING -> transcodingService.recoverStaleJobs();
            case MODERATION -> moderationService.recoverStaleJobs();
            case THUMBNAIL -> thumbnailService.recoverStaleJobs();
        };
    }

    private Document stored(Kind kind, String jobId) {
        return mongoTemplate.getCollection(kind.collection).find(new Document("_id", new ObjectId(jobId))).first();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
