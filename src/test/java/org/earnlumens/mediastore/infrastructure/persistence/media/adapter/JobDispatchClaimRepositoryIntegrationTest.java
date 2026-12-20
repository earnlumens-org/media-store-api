package org.earnlumens.mediastore.infrastructure.persistence.media.adapter;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import de.flapdoodle.embed.mongo.commands.ServerAddress;
import de.flapdoodle.embed.mongo.distribution.Version;
import de.flapdoodle.embed.mongo.transitions.Mongod;
import de.flapdoodle.embed.mongo.transitions.RunningMongodProcess;
import de.flapdoodle.reverse.TransitionWalker;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.earnlumens.mediastore.domain.media.model.ModerationJob;
import org.earnlumens.mediastore.domain.media.model.ThumbnailJob;
import org.earnlumens.mediastore.domain.media.model.TranscodingJob;
import org.earnlumens.mediastore.domain.media.repository.ModerationJobRepository;
import org.earnlumens.mediastore.domain.media.repository.ThumbnailJobRepository;
import org.earnlumens.mediastore.domain.media.repository.TranscodingJobRepository;
import org.earnlumens.mediastore.infrastructure.persistence.media.mapper.ModerationJobMapperImpl;
import org.earnlumens.mediastore.infrastructure.persistence.media.mapper.ThumbnailJobMapperImpl;
import org.earnlumens.mediastore.infrastructure.persistence.media.mapper.TranscodingJobMapperImpl;
import org.earnlumens.mediastore.infrastructure.persistence.media.repository.ModerationJobMongoRepository;
import org.earnlumens.mediastore.infrastructure.persistence.media.repository.ThumbnailJobMongoRepository;
import org.earnlumens.mediastore.infrastructure.persistence.media.repository.TranscodingJobMongoRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * EL-CON-001 (I-26): the atomic claim of a job for dispatch and its release,
 * through the three job repositories against a real mongod.
 */
class JobDispatchClaimRepositoryIntegrationTest {

    private static final String T = "earnlumens";
    private static final String OTHER_TENANT = "acme";
    /** With nanoseconds, as LocalDateTime.now() gives it; the database keeps milliseconds. */
    private static final LocalDateTime CLAIMED_AT = LocalDateTime.of(2026, 12, 20, 18, 0, 0, 123_456_789);

    enum Kind {
        TRANSCODING(TranscodingJobRepositoryImpl.COLLECTION, List.of("DISPATCHED", "PROCESSING", "COMPLETED", "FAILED", "DEAD")),
        MODERATION(ModerationJobRepositoryImpl.COLLECTION, List.of("DISPATCHED", "PROCESSING", "COMPLETED", "FAILED", "DEAD")),
        THUMBNAIL(ThumbnailJobRepositoryImpl.COLLECTION, List.of("DISPATCHED", "PROCESSING", "COMPLETED", "SKIPPED", "FAILED", "DEAD"));

        final String collection;
        final List<String> statusesThatAreNotPending;

        Kind(String collection, List<String> statusesThatAreNotPending) {
            this.collection = collection;
            this.statusesThatAreNotPending = statusesThatAreNotPending;
        }
    }

    /** How the {@code _id} of the job is stored. */
    enum StoredId { OBJECT_ID, LEGACY_STRING }

    private static TransitionWalker.ReachedState<RunningMongodProcess> mongod;
    private static MongoClient client;

    private MongoTemplate template;
    private TranscodingJobRepository transcoding;
    private ModerationJobRepository moderation;
    private ThumbnailJobRepository thumbnail;

    @BeforeAll
    static void startMongod() {
        mongod = Mongod.instance().start(Version.Main.V7_0);
        ServerAddress address = mongod.current().getServerAddress();
        client = MongoClients.create("mongodb://" + address.getHost() + ":" + address.getPort());
    }

    @AfterAll
    static void stopMongod() {
        if (client != null) client.close();
        if (mongod != null) mongod.close();
    }

    @BeforeEach
    void freshDatabase() {
        template = new MongoTemplate(client, "claims_" + UUID.randomUUID().toString().replace("-", ""));
        MongoRepositoryFactory factory = new MongoRepositoryFactory(template);
        transcoding = new TranscodingJobRepositoryImpl(
                factory.getRepository(TranscodingJobMongoRepository.class), new TranscodingJobMapperImpl(), template);
        moderation = new ModerationJobRepositoryImpl(
                factory.getRepository(ModerationJobMongoRepository.class), new ModerationJobMapperImpl(), template);
        thumbnail = new ThumbnailJobRepositoryImpl(
                factory.getRepository(ThumbnailJobMongoRepository.class), new ThumbnailJobMapperImpl(), template);
    }

    @AfterEach
    void dropDatabase() {
        template.getDb().drop();
    }

    static Stream<Arguments> kindsByStoredId() {
        return Stream.of(Kind.values()).flatMap(kind ->
                Stream.of(StoredId.values()).map(storedId -> Arguments.of(kind, storedId)));
    }

    static Stream<Arguments> kindsByStatusThatIsNotPending() {
        return Stream.of(Kind.values()).flatMap(kind ->
                kind.statusesThatAreNotPending.stream().map(status -> Arguments.of(kind, status)));
    }

    // ── The claim ──

    @ParameterizedTest(name = "sixteen simultaneous claims, one winner · {0}")
    @EnumSource(Kind.class)
    void ofSixteenSimultaneousClaims_exactlyOneWins(Kind kind) throws Exception {
        String job = seed(kind, StoredId.OBJECT_ID, "PENDING", 0);

        int claimers = 16;
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(claimers);
        List<Future<Optional<LocalDateTime>>> attempts = new ArrayList<>();
        for (int i = 0; i < claimers; i++) {
            LocalDateTime mine = CLAIMED_AT.plusSeconds(i);
            attempts.add(pool.submit(() -> {
                go.await();
                return claim(kind, T, job, mine);
            }));
        }
        go.countDown();
        List<LocalDateTime> winners = new ArrayList<>();
        for (Future<Optional<LocalDateTime>> attempt : attempts) {
            attempt.get(30, TimeUnit.SECONDS).ifPresent(winners::add);
        }
        pool.shutdown();

        assertThat(winners).as("claims granted").hasSize(1);
        Document stored = stored(kind, job);
        assertThat(stored.getString("status")).isEqualTo("DISPATCHED");
        // The stored instants are the winner's, not a later loser's.
        assertThat(stored.getDate("dispatchedAt")).isEqualTo(toDate(winners.get(0)));
        assertThat(stored.getDate("lastHeartbeat")).isEqualTo(stored.getDate("dispatchedAt"));
    }

    @ParameterizedTest(name = "claim stamps the job and returns it as stored · {0} · {1}")
    @MethodSource("kindsByStoredId")
    void claim_marksTheJobDispatched_stampsBothInstants_andReturnsItAsStored(Kind kind, StoredId storedId) {
        String job = seed(kind, storedId, "PENDING", 1);

        Optional<LocalDateTime> claimedAt = claim(kind, T, job, CLAIMED_AT);

        LocalDateTime kept = CLAIMED_AT.truncatedTo(ChronoUnit.MILLIS);
        assertThat(claimedAt).as("dispatchedAt of the returned job").contains(kept);
        Document stored = stored(kind, job);
        assertThat(stored.getString("status")).isEqualTo("DISPATCHED");
        assertThat(stored.getDate("dispatchedAt")).isEqualTo(toDate(kept));
        assertThat(stored.getDate("lastHeartbeat")).isEqualTo(toDate(kept));
        assertThat(stored.getDate("updatedAt")).isEqualTo(toDate(kept));
        // Nothing else moves, and the document is neither duplicated nor re-keyed.
        assertThat(stored.getInteger("retryCount")).isEqualTo(1);
        assertThat(stored.getString("sourceR2Key")).isEqualTo("private/media/source");
        assertThat(stored.get("_id")).isInstanceOf(storedId == StoredId.LEGACY_STRING ? String.class : ObjectId.class);
        assertThat(template.getCollection(kind.collection).countDocuments()).isEqualTo(1);
    }

    @ParameterizedTest(name = "a job that is not PENDING cannot be claimed · {0} · {1}")
    @MethodSource("kindsByStatusThatIsNotPending")
    void jobThatIsNotPending_cannotBeClaimed_andIsLeftUntouched(Kind kind, String status) {
        String job = seed(kind, StoredId.OBJECT_ID, status, 0);
        Document before = stored(kind, job);

        assertThat(claim(kind, T, job, CLAIMED_AT)).isEmpty();

        assertThat(stored(kind, job)).isEqualTo(before);
    }

    @ParameterizedTest(name = "another tenant, an unknown id and no id claim nothing · {0}")
    @EnumSource(Kind.class)
    void anotherTenant_anUnknownId_andNoId_claimNothing(Kind kind) {
        String job = seed(kind, StoredId.OBJECT_ID, "PENDING", 0);
        Document before = stored(kind, job);

        assertThat(claim(kind, OTHER_TENANT, job, CLAIMED_AT)).isEmpty();
        assertThat(claim(kind, T, new ObjectId().toHexString(), CLAIMED_AT)).isEmpty();
        assertThat(claim(kind, T, "not-an-object-id", CLAIMED_AT)).isEmpty();
        assertThat(claim(kind, T, null, CLAIMED_AT)).isEmpty();

        assertThat(stored(kind, job)).isEqualTo(before);
        assertThat(template.getCollection(kind.collection).countDocuments()).isEqualTo(1);
    }

    /** What the watchdogs query. Without a heartbeat instant on the claim, two of the three would never see the job. */
    @ParameterizedTest(name = "a claimed job is stale once the cutoff passes its claim · {0}")
    @EnumSource(Kind.class)
    void claimedJob_isStaleForTheWatchdog_onceTheCutoffPassesItsClaim_andNotBefore(Kind kind) {
        String job = seed(kind, StoredId.OBJECT_ID, "PENDING", 0);
        LocalDateTime claimedAt = claim(kind, T, job, CLAIMED_AT).orElseThrow();

        assertThat(staleIds(kind, claimedAt)).as("stale with the cutoff at the claim").doesNotContain(job);
        assertThat(staleIds(kind, claimedAt.plus(1, ChronoUnit.MILLIS))).as("stale with the cutoff after the claim")
                .containsExactly(job);
    }

    // ── The confirmation ──

    @ParameterizedTest(name = "confirm moves the heartbeat instant and keeps the claim · {0} · {1}")
    @MethodSource("kindsByStoredId")
    void confirm_movesTheHeartbeatInstantToWhenTheWorkerWasStarted_andKeepsTheClaim(Kind kind, StoredId storedId) {
        String job = seed(kind, storedId, "PENDING", 1);
        LocalDateTime claimedAt = claim(kind, T, job, CLAIMED_AT).orElseThrow();
        LocalDateTime startedAt = CLAIMED_AT.plusSeconds(200);

        assertThat(confirm(kind, T, job, claimedAt, startedAt)).isTrue();

        Document stored = stored(kind, job);
        assertThat(stored.getString("status")).isEqualTo("DISPATCHED");
        assertThat(stored.getDate("dispatchedAt")).isEqualTo(toDate(claimedAt));
        assertThat(stored.getDate("lastHeartbeat")).isEqualTo(toDate(startedAt.truncatedTo(ChronoUnit.MILLIS)));
        assertThat(stored.getInteger("retryCount")).isEqualTo(1);
        assertThat(template.getCollection(kind.collection).countDocuments()).isEqualTo(1);
        // The watchdog counts from the worker's start, not from the claim.
        assertThat(staleIds(kind, claimedAt.plusSeconds(120))).doesNotContain(job);
        assertThat(staleIds(kind, startedAt.plusSeconds(1))).containsExactly(job);
        // Confirming twice is harmless, and the claim can still be told apart.
        assertThat(confirm(kind, T, job, claimedAt, startedAt)).isTrue();
        assertThat(release(kind, T, job, claimedAt)).isTrue();
    }

    @ParameterizedTest(name = "confirm leaves a job that no longer carries the claim · {0}")
    @EnumSource(Kind.class)
    void confirm_leavesAJobThatNoLongerCarriesTheClaim(Kind kind) {
        String job = seed(kind, StoredId.OBJECT_ID, "PENDING", 0);
        LocalDateTime claimedAt = claim(kind, T, job, CLAIMED_AT).orElseThrow();
        LocalDateTime startedAt = CLAIMED_AT.plusSeconds(200);
        Document claimed = stored(kind, job);

        assertThat(confirm(kind, OTHER_TENANT, job, claimedAt, startedAt)).isFalse();
        assertThat(confirm(kind, T, job, claimedAt.plusSeconds(5), startedAt)).isFalse();
        assertThat(confirm(kind, T, job, null, startedAt)).isFalse();
        assertThat(confirm(kind, T, job, claimedAt, null)).isFalse();
        assertThat(confirm(kind, T, null, claimedAt, startedAt)).isFalse();
        assertThat(stored(kind, job)).isEqualTo(claimed);

        // The worker reported in before the dispatch returned: its own heartbeat stands.
        template.getCollection(kind.collection).updateOne(new Document("_id", new ObjectId(job)),
                new Document("$set", new Document("status", "PROCESSING").append("lastHeartbeat", toDate(CLAIMED_AT.plusSeconds(30)))));
        Document running = stored(kind, job);
        assertThat(confirm(kind, T, job, claimedAt, startedAt)).isFalse();
        assertThat(stored(kind, job)).isEqualTo(running);

        // Re-queued meanwhile: not resurrected.
        template.getCollection(kind.collection).updateOne(new Document("_id", new ObjectId(job)),
                new Document("$set", new Document("status", "PENDING")));
        Document requeued = stored(kind, job);
        assertThat(confirm(kind, T, job, claimedAt, startedAt)).isFalse();
        assertThat(stored(kind, job)).isEqualTo(requeued);
    }

    // ── The release ──

    @ParameterizedTest(name = "release gives the claim back at no cost · {0} · {1}")
    @MethodSource("kindsByStoredId")
    void release_withTheClaimsInstant_makesTheJobPendingAgain_atNoCostInRetries(Kind kind, StoredId storedId) {
        String job = seed(kind, storedId, "PENDING", 1);
        LocalDateTime claimedAt = claim(kind, T, job, CLAIMED_AT).orElseThrow();

        assertThat(release(kind, T, job, claimedAt)).isTrue();

        Document stored = stored(kind, job);
        assertThat(stored.getString("status")).isEqualTo("PENDING");
        assertThat(stored.containsKey("dispatchedAt")).isFalse();
        assertThat(stored.containsKey("lastHeartbeat")).isFalse();
        assertThat(stored.getInteger("retryCount")).isEqualTo(1);
        assertThat(template.getCollection(kind.collection).countDocuments()).isEqualTo(1);
        // And it can be claimed again.
        assertThat(claim(kind, T, job, CLAIMED_AT.plusMinutes(1))).isPresent();
    }

    @ParameterizedTest(name = "release accepts the instant as it was passed to the claim · {0}")
    @EnumSource(Kind.class)
    void release_acceptsTheInstantAsItWasPassedToTheClaim_nanosecondsIncluded(Kind kind) {
        String job = seed(kind, StoredId.OBJECT_ID, "PENDING", 0);
        claim(kind, T, job, CLAIMED_AT);

        assertThat(release(kind, T, job, CLAIMED_AT)).isTrue();
        assertThat(stored(kind, job).getString("status")).isEqualTo("PENDING");
    }

    /** A dispatcher that fails late must not undo a claim taken since by someone else. */
    @ParameterizedTest(name = "release does not undo a later claim · {0}")
    @EnumSource(Kind.class)
    void release_withTheInstantOfAnEarlierClaim_doesNotUndoALaterOne(Kind kind) {
        String job = seed(kind, StoredId.OBJECT_ID, "PENDING", 0);
        LocalDateTime earlier = claim(kind, T, job, CLAIMED_AT).orElseThrow();
        assertThat(release(kind, T, job, earlier)).isTrue();
        LocalDateTime later = claim(kind, T, job, CLAIMED_AT.plusMinutes(3)).orElseThrow();
        Document before = stored(kind, job);

        assertThat(release(kind, T, job, earlier)).isFalse();

        assertThat(stored(kind, job)).isEqualTo(before);
        assertThat(release(kind, T, job, later)).isTrue();
    }

    @ParameterizedTest(name = "release leaves a job that moved on · {0}")
    @EnumSource(Kind.class)
    void release_leavesAJobThatMovedOn_orBelongsToAnotherTenant(Kind kind) {
        String job = seed(kind, StoredId.OBJECT_ID, "PENDING", 0);
        LocalDateTime claimedAt = claim(kind, T, job, CLAIMED_AT).orElseThrow();

        assertThat(release(kind, OTHER_TENANT, job, claimedAt)).isFalse();
        assertThat(release(kind, T, job, null)).isFalse();
        assertThat(release(kind, T, null, claimedAt)).isFalse();
        assertThat(stored(kind, job).getString("status")).isEqualTo("DISPATCHED");

        // The worker reported in: the job is running.
        template.getCollection(kind.collection).updateOne(new Document("_id", new ObjectId(job)),
                new Document("$set", new Document("status", "PROCESSING")));
        Document running = stored(kind, job);

        assertThat(release(kind, T, job, claimedAt)).isFalse();
        assertThat(stored(kind, job)).isEqualTo(running);
    }

    // ── The three repositories behind one vocabulary ──

    /** Claims and returns the dispatchedAt of the job the repository hands back. */
    private Optional<LocalDateTime> claim(Kind kind, String tenant, String jobId, LocalDateTime at) {
        return switch (kind) {
            case TRANSCODING -> transcoding.claimForDispatch(tenant, jobId, at).map(job -> {
                assertThat(job.getStatus().name()).isEqualTo("DISPATCHED");
                assertThat(job.getId()).isEqualTo(jobId);
                return job.getDispatchedAt();
            });
            case MODERATION -> moderation.claimForDispatch(tenant, jobId, at).map(job -> {
                assertThat(job.getStatus().name()).isEqualTo("DISPATCHED");
                assertThat(job.getId()).isEqualTo(jobId);
                return job.getDispatchedAt();
            });
            case THUMBNAIL -> thumbnail.claimForDispatch(tenant, jobId, at).map(job -> {
                assertThat(job.getStatus().name()).isEqualTo("DISPATCHED");
                assertThat(job.getId()).isEqualTo(jobId);
                return job.getDispatchedAt();
            });
        };
    }

    private boolean confirm(Kind kind, String tenant, String jobId, LocalDateTime claimedAt, LocalDateTime startedAt) {
        return switch (kind) {
            case TRANSCODING -> transcoding.confirmDispatch(tenant, jobId, claimedAt, startedAt);
            case MODERATION -> moderation.confirmDispatch(tenant, jobId, claimedAt, startedAt);
            case THUMBNAIL -> thumbnail.confirmDispatch(tenant, jobId, claimedAt, startedAt);
        };
    }

    private boolean release(Kind kind, String tenant, String jobId, LocalDateTime claimedAt) {
        return switch (kind) {
            case TRANSCODING -> transcoding.releaseDispatchClaim(tenant, jobId, claimedAt);
            case MODERATION -> moderation.releaseDispatchClaim(tenant, jobId, claimedAt);
            case THUMBNAIL -> thumbnail.releaseDispatchClaim(tenant, jobId, claimedAt);
        };
    }

    private List<String> staleIds(Kind kind, LocalDateTime cutoff) {
        return switch (kind) {
            case TRANSCODING -> transcoding.findAllStaleJobs(cutoff, 10).stream().map(TranscodingJob::getId).toList();
            case MODERATION -> moderation.findAllStaleJobs(cutoff, 10).stream().map(ModerationJob::getId).toList();
            case THUMBNAIL -> thumbnail.findAllStaleJobs(cutoff, 10).stream().map(ThumbnailJob::getId).toList();
        };
    }

    /** Writes a job directly, with the requested _id type; returns its hex id. */
    private String seed(Kind kind, StoredId storedId, String status, int retryCount) {
        ObjectId oid = new ObjectId();
        Document job = new Document("_id", storedId == StoredId.LEGACY_STRING ? oid.toHexString() : oid)
                .append("tenantId", T)
                .append("sourceR2Key", "private/media/source")
                .append("status", status)
                .append("retryCount", retryCount)
                .append("maxRetries", 3)
                .append("createdAt", toDate(CLAIMED_AT.minusHours(1)))
                .append("updatedAt", toDate(CLAIMED_AT.minusHours(1)));
        switch (kind) {
            case TRANSCODING -> job.append("entryId", new ObjectId().toHexString()).append("assetId", new ObjectId().toHexString());
            case MODERATION -> job.append("entryId", new ObjectId().toHexString()).append("entryType", "VIDEO");
            case THUMBNAIL -> job.append("ownerId", new ObjectId().toHexString()).append("kind", "THUMBNAIL");
        }
        template.getCollection(kind.collection).insertOne(job);
        return oid.toHexString();
    }

    private Document stored(Kind kind, String hexId) {
        List<Document> matches = template.getCollection(kind.collection)
                .find(ModerationJobRepositoryImpl.idFilter(hexId)).into(new ArrayList<>());
        assertThat(matches).as("exactly one document for id %s", hexId).hasSize(1);
        return matches.get(0);
    }

    private Date toDate(LocalDateTime t) {
        return template.getConverter().getConversionService().convert(t, Date.class);
    }
}
