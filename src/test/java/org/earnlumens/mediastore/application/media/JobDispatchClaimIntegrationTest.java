package org.earnlumens.mediastore.application.media;

import org.bson.Document;
import org.bson.types.ObjectId;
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
import org.earnlumens.mediastore.domain.media.port.ModerationDispatchPort;
import org.earnlumens.mediastore.domain.media.port.ThumbnailDispatchPort;
import org.earnlumens.mediastore.domain.media.port.TranscodingDispatchPort;
import org.earnlumens.mediastore.domain.media.repository.EntryRepository;
import org.earnlumens.mediastore.domain.media.repository.ModerationJobRepository;
import org.earnlumens.mediastore.domain.media.repository.ThumbnailJobRepository;
import org.earnlumens.mediastore.domain.media.repository.TranscodingJobRepository;
import org.earnlumens.mediastore.infrastructure.config.ModerationConfig;
import org.earnlumens.mediastore.infrastructure.config.ThumbnailConfig;
import org.earnlumens.mediastore.infrastructure.config.TranscodingConfig;
import org.earnlumens.mediastore.infrastructure.tenant.TenantContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * EL-CON-001 (I-26): a job is claimed before a worker is started for it, so it
 * is dispatched once however many dispatchers look at it, and a job that stays
 * claimed with no worker is recovered by the watchdog.
 *
 * <p>Full application context against an ephemeral mongod. The dispatchers,
 * the scheduler lock, the three job services, their watchdog logic and the
 * repositories are the real ones. The only stand-in is the boundary with
 * Cloud Run: the three dispatch ports record what they are asked to start.
 * Every case runs for the three job kinds.
 */
@SpringBootTest
@ActiveProfiles("test")
class JobDispatchClaimIntegrationTest {

    private static final String TENANT = "earnlumens";

    enum Kind {
        TRANSCODING("transcoding_jobs", "transcoding-dispatcher"),
        MODERATION("moderation_jobs", "moderation-dispatcher"),
        THUMBNAIL("thumbnail_jobs", "thumbnail-dispatcher");

        final String collection;
        final String lock;

        Kind(String collection, String lock) {
            this.collection = collection;
            this.lock = lock;
        }
    }

    /** What stands in for Cloud Run: records every start it is asked for. */
    static final class Workers {
        final Map<String, AtomicInteger> started = new ConcurrentHashMap<>();
        volatile Set<String> unavailableFor = Set.of();
        volatile long startTakesMs = 0;
        volatile Consumer<String> whileStarting = id -> { };

        void start(String jobId) {
            started.computeIfAbsent(jobId, k -> new AtomicInteger()).incrementAndGet();
            whileStarting.accept(jobId);
            if (startTakesMs > 0) {
                try {
                    Thread.sleep(startTakesMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (unavailableFor.contains(jobId)) {
                throw new IllegalStateException("Cloud Run unavailable");
            }
        }

        int startsOf(String jobId) {
            AtomicInteger n = started.get(jobId);
            return n == null ? 0 : n.get();
        }

        void reset() {
            started.clear();
            unavailableFor = Set.of();
            startTakesMs = 0;
            whileStarting = id -> { };
        }
    }

    @TestConfiguration
    static class CloudRunBoundary {
        @Bean
        Workers workers() {
            return new Workers();
        }

        @Bean
        @Primary
        TranscodingDispatchPort recordingTranscodingPort(Workers workers) {
            return job -> workers.start(job.getId());
        }

        @Bean
        @Primary
        ModerationDispatchPort recordingModerationPort(Workers workers) {
            return job -> workers.start(job.getId());
        }

        @Bean
        @Primary
        ThumbnailDispatchPort recordingThumbnailPort(Workers workers) {
            return job -> workers.start(job.getId());
        }
    }

    @Autowired private Workers workers;
    @Autowired private MongoTemplate mongoTemplate;
    @Autowired private EntryRepository entryRepository;

    @Autowired private TranscodingJobRepository transcodingJobs;
    @Autowired private ModerationJobRepository moderationJobs;
    @Autowired private ThumbnailJobRepository thumbnailJobs;

    @Autowired private TranscodingJobService transcodingService;
    @Autowired private ModerationJobService moderationService;
    @Autowired private ThumbnailJobService thumbnailService;

    @Autowired private TranscodingDispatcher transcodingDispatcher;
    @Autowired private ModerationDispatcher moderationDispatcher;
    @Autowired private ThumbnailDispatcher thumbnailDispatcher;

    @Autowired private TranscodingConfig transcodingConfig;
    @Autowired private ModerationConfig moderationConfig;
    @Autowired private ThumbnailConfig thumbnailConfig;

    @BeforeEach
    void emptyQueues() {
        workers.reset();
        for (Kind kind : Kind.values()) {
            mongoTemplate.getCollection(kind.collection).deleteMany(new Document());
        }
        mongoTemplate.getCollection("scheduler_locks").deleteMany(new Document());
    }

    // ── Dispatched once, however many dispatchers ──

    /**
     * Four dispatch cycles at the same instant over the same three PENDING
     * jobs, as when the scheduler lock fails open. Starting a worker is slow
     * enough that every cycle has read the queue before any job is marked.
     */
    @ParameterizedTest(name = "simultaneous cycles start each job once · {0}")
    @EnumSource(Kind.class)
    void simultaneousDispatchCycles_startEachJobOnce(Kind kind) throws Exception {
        List<String> jobs = List.of(pendingJob(kind, 0), pendingJob(kind, 0), pendingJob(kind, 0));
        workers.startTakesMs = 150;

        int cycles = 4;
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(cycles);
        List<Future<Integer>> results = new ArrayList<>();
        for (int i = 0; i < cycles; i++) {
            results.add(pool.submit(() -> {
                go.await();
                AtomicInteger dispatched = new AtomicInteger();
                TenantContext.runWithoutTenant(() -> dispatched.set(dispatchCycle(kind)));
                return dispatched.get();
            }));
        }
        go.countDown();
        int reported = 0;
        for (Future<Integer> result : results) {
            reported += result.get(30, TimeUnit.SECONDS);
        }
        pool.shutdown();

        for (String job : jobs) {
            assertThat(workers.startsOf(job)).as("workers started for job %s", job).isEqualTo(1);
            assertThat(stored(kind, job).getString("status")).isEqualTo("DISPATCHED");
        }
        assertThat(reported).as("jobs the cycles report as dispatched").isEqualTo(jobs.size());
    }

    /**
     * The real dispatcher, behind the real scheduler lock: its lease lapses
     * while a worker is still being started, and the next cycle runs.
     */
    @ParameterizedTest(name = "lease lapses mid-cycle, no second start · {0}")
    @EnumSource(Kind.class)
    void leaseLapsesMidCycle_theNextCycleDoesNotStartTheJobAgain(Kind kind) throws Exception {
        String job = pendingJob(kind, 0);

        CountDownLatch firstCycleIsStartingTheWorker = new CountDownLatch(1);
        CountDownLatch workerStarted = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        workers.whileStarting = id -> {
            if (calls.incrementAndGet() == 1) {
                firstCycleIsStartingTheWorker.countDown();
                await(workerStarted);
            }
        };

        Thread firstCycle = new Thread(() -> runDispatcher(kind));
        firstCycle.start();
        assertThat(firstCycleIsStartingTheWorker.await(20, TimeUnit.SECONDS)).isTrue();

        // The lease runs out before the first cycle is done.
        mongoTemplate.getCollection("scheduler_locks").updateOne(
                new Document("_id", kind.lock), new Document("$set", new Document("lockedUntil", new Date(0))));
        runDispatcher(kind);

        workerStarted.countDown();
        firstCycle.join(20_000);

        assertThat(workers.startsOf(job)).as("workers started for the job").isEqualTo(1);
        assertThat(stored(kind, job).getString("status")).isEqualTo("DISPATCHED");
    }

    // ── A dispatch that fails ──

    @ParameterizedTest(name = "dispatch fails: held, then PENDING, then dispatched · {0}")
    @EnumSource(Kind.class)
    void dispatchFails_theJobIsHeldMeanwhile_thenPendingAgain_andTheNextCycleDispatchesIt(Kind kind) {
        String job = pendingJob(kind, 0);
        AtomicReference<String> statusWhileStarting = new AtomicReference<>();
        workers.whileStarting = id -> statusWhileStarting.set(stored(kind, id).getString("status"));
        workers.unavailableFor = Set.of(job);

        assertThat(dispatchCycle(kind)).isZero();

        assertThat(statusWhileStarting.get())
                .as("status in the database while the worker is being started").isEqualTo("DISPATCHED");
        Document afterFailure = stored(kind, job);
        assertThat(afterFailure.getString("status")).isEqualTo("PENDING");
        assertThat(afterFailure.get("dispatchedAt")).isNull();
        assertThat(afterFailure.get("lastHeartbeat")).isNull();
        assertThat(afterFailure.getInteger("retryCount")).as("a failed dispatch costs no retry").isZero();

        workers.unavailableFor = Set.of();
        assertThat(dispatchCycle(kind)).isEqualTo(1);

        assertThat(workers.startsOf(job)).as("one failed attempt and one that started the worker").isEqualTo(2);
        Document dispatched = stored(kind, job);
        assertThat(dispatched.getString("status")).isEqualTo("DISPATCHED");
        assertThat(dispatched.getDate("dispatchedAt")).isNotNull();
        // Confirmed once the worker was started: the heartbeat instant is not earlier than the claim.
        assertThat(dispatched.getDate("lastHeartbeat")).isAfterOrEqualTo(dispatched.getDate("dispatchedAt"));
    }

    @ParameterizedTest(name = "one dispatch failing does not hold back the others · {0}")
    @EnumSource(Kind.class)
    void oneDispatchFailing_doesNotHoldBackTheOthers(Kind kind) {
        String failing = pendingJob(kind, 0);
        String healthy = pendingJob(kind, 0);
        workers.unavailableFor = Set.of(failing);

        assertThat(dispatchCycle(kind)).isEqualTo(1);

        assertThat(stored(kind, failing).getString("status")).isEqualTo("PENDING");
        assertThat(stored(kind, healthy).getString("status")).isEqualTo("DISPATCHED");
        assertThat(workers.startsOf(healthy)).isEqualTo(1);
    }

    // ── A job left claimed with no worker: the watchdog's thresholds ──

    /**
     * The state a claim leaves when nothing follows it: the instance died
     * between the claim and the dispatch, or the claim could not be given back.
     */
    @ParameterizedTest(name = "job left claimed is recovered after the heartbeat timeout · {0}")
    @EnumSource(Kind.class)
    void jobLeftClaimed_isNotDispatchedAgain_andTheWatchdogRecoversItAfterTheHeartbeatTimeout(Kind kind) {
        String job = pendingJob(kind, 0);
        int timeout = heartbeatTimeoutSeconds(kind);

        leaveClaimed(kind, job, LocalDateTime.now());
        assertThat(watchdogCycle(kind)).as("recovered right after the claim").isZero();
        assertThat(dispatchCycle(kind)).as("dispatched while it is held").isZero();
        assertThat(stored(kind, job).getString("status")).isEqualTo("DISPATCHED");

        leaveClaimed(kind, job, LocalDateTime.now().minusSeconds(timeout - 10));
        assertThat(watchdogCycle(kind)).as("recovered before the heartbeat timeout").isZero();
        assertThat(stored(kind, job).getString("status")).isEqualTo("DISPATCHED");

        leaveClaimed(kind, job, LocalDateTime.now().minusSeconds(timeout + 1));
        assertThat(watchdogCycle(kind)).as("recovered once the heartbeat timeout has passed").isEqualTo(1);
        Document recovered = stored(kind, job);
        assertThat(recovered.getString("status")).isEqualTo("PENDING");
        assertThat(recovered.getInteger("retryCount")).isEqualTo(1);
        assertThat(workers.startsOf(job)).as("workers started so far").isZero();

        assertThat(dispatchCycle(kind)).isEqualTo(1);
        assertThat(workers.startsOf(job)).isEqualTo(1);
        assertThat(stored(kind, job).getString("status")).isEqualTo("DISPATCHED");
    }

    @ParameterizedTest(name = "job left claimed with no retries left is closed · {0}")
    @EnumSource(Kind.class)
    void jobLeftClaimedWithNoRetriesLeft_isClosedByTheWatchdog_notDispatched(Kind kind) {
        String job = pendingJob(kind, maxRetries(kind));
        leaveClaimed(kind, job, LocalDateTime.now().minusSeconds(heartbeatTimeoutSeconds(kind) + 1));

        assertThat(watchdogCycle(kind)).isEqualTo(1);

        assertThat(stored(kind, job).getString("status")).isEqualTo("DEAD");
        assertThat(dispatchCycle(kind)).isZero();
        assertThat(workers.startsOf(job)).isZero();
    }

    // ── The three job kinds behind one vocabulary ──

    private String pendingJob(Kind kind, int retryCount) {
        String unique = UUID.randomUUID().toString();
        switch (kind) {
            case TRANSCODING -> {
                TranscodingJob job = new TranscodingJob();
                job.setTenantId(TENANT);
                job.setEntryId("i26-entry-" + unique);
                job.setAssetId("i26-asset-" + unique);
                job.setSourceR2Key("private/media/i26/" + unique + "/full/video.mp4");
                job.setStatus(TranscodingJobStatus.PENDING);
                job.setRetryCount(retryCount);
                job.setMaxRetries(maxRetries(kind));
                return transcodingJobs.save(job).getId();
            }
            case MODERATION -> {
                // The moderation watchdog closes jobs whose entry no longer exists: give it one.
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
                job.setRetryCount(retryCount);
                job.setMaxRetries(maxRetries(kind));
                return moderationJobs.save(job).getId();
            }
            default -> {
                ThumbnailJob job = new ThumbnailJob();
                job.setTenantId(TENANT);
                job.setOwnerId("i26-owner-" + unique);
                job.setKind(ThumbnailJobKind.THUMBNAIL);
                job.setSourceR2Key("private/media/i26/" + unique + "/thumbnail/source.png");
                job.setStatus(ThumbnailJobStatus.PENDING);
                job.setRetryCount(retryCount);
                job.setMaxRetries(maxRetries(kind));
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

    private void runDispatcher(Kind kind) {
        switch (kind) {
            case TRANSCODING -> transcodingDispatcher.run();
            case MODERATION -> moderationDispatcher.run();
            case THUMBNAIL -> thumbnailDispatcher.run();
        }
    }

    private int heartbeatTimeoutSeconds(Kind kind) {
        return switch (kind) {
            case TRANSCODING -> transcodingConfig.getHeartbeatTimeoutSeconds();
            case MODERATION -> moderationConfig.getHeartbeatTimeoutSeconds();
            case THUMBNAIL -> thumbnailConfig.getHeartbeatTimeoutSeconds();
        };
    }

    private int maxRetries(Kind kind) {
        return switch (kind) {
            case TRANSCODING -> transcodingConfig.getMaxRetries();
            case MODERATION -> moderationConfig.getMaxRetries();
            case THUMBNAIL -> thumbnailConfig.getMaxRetries();
        };
    }

    /** Writes exactly what a claim writes: DISPATCHED, with both instants set to the claim's. */
    private void leaveClaimed(Kind kind, String jobId, LocalDateTime claimedAt) {
        Date at = Date.from(claimedAt.atZone(ZoneId.systemDefault()).toInstant());
        mongoTemplate.getCollection(kind.collection).updateOne(
                new Document("_id", new ObjectId(jobId)),
                new Document("$set", new Document("status", "DISPATCHED")
                        .append("dispatchedAt", at).append("lastHeartbeat", at)));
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
