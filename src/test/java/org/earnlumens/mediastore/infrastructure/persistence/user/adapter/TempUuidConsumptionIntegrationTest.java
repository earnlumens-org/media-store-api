package org.earnlumens.mediastore.infrastructure.persistence.user.adapter;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import de.flapdoodle.embed.mongo.commands.ServerAddress;
import de.flapdoodle.embed.mongo.distribution.Version;
import de.flapdoodle.embed.mongo.transitions.Mongod;
import de.flapdoodle.embed.mongo.transitions.RunningMongodProcess;
import de.flapdoodle.reverse.TransitionWalker;
import org.bson.Document;
import org.earnlumens.mediastore.application.auth.AuthService;
import org.earnlumens.mediastore.application.user.UserService;
import org.earnlumens.mediastore.domain.media.repository.CollectionRepository;
import org.earnlumens.mediastore.domain.media.repository.EntryRepository;
import org.earnlumens.mediastore.domain.user.model.User;
import org.earnlumens.mediastore.infrastructure.config.AuthIndexMigration;
import org.earnlumens.mediastore.infrastructure.persistence.user.mapper.UserMapperImpl;
import org.earnlumens.mediastore.infrastructure.persistence.user.repository.UserMongoRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * SECURITY-TODO §5: the login tempUUID must be redeemable exactly once, even under
 * concurrent {@code POST /api/auth/session}. Runs the real {@link AuthService} →
 * {@link UserService} → {@link UserRepositoryImpl} chain against an embedded mongod.
 */
class TempUuidConsumptionIntegrationTest {

    private static final String COLLECTION = "users";

    private static TransitionWalker.ReachedState<RunningMongodProcess> mongod;
    private static MongoClient client;

    private MongoTemplate template;
    private AuthService authService;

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
        template = new MongoTemplate(client, "tuuid_" + UUID.randomUUID().toString().replace("-", ""));
        new AuthIndexMigration(template).run(null);
        UserMongoRepository mongoRepository =
                new MongoRepositoryFactory(template).getRepository(UserMongoRepository.class);
        UserRepositoryImpl repository = new UserRepositoryImpl(mongoRepository, new UserMapperImpl(), template);
        authService = new AuthService(new UserService(repository),
                mock(EntryRepository.class), mock(CollectionRepository.class));
    }

    @AfterEach
    void dropDatabase() {
        template.getDb().drop();
    }

    @Test
    void validUuid_isRedeemedOnce_andTempFieldsAreRemoved() {
        String uuid = insertUser("u1", Instant.now().minusSeconds(30));

        Optional<User> result = authService.findUserByTempUUID(uuid);

        assertThat(result).isPresent();
        assertThat(result.get().getOauthUserId()).isEqualTo("oauth-u1");
        assertThat(result.get().getTempUUID()).isNull();
        assertThat(result.get().getTempUUIDCreatedAt()).isNull();

        Document stored = template.getCollection(COLLECTION).find(new Document("_id", "u1")).first();
        assertThat(stored).isNotNull();
        assertThat(stored).doesNotContainKeys("tempUUID", "tempUUIDCreatedAt");
        assertThat(stored.getString("username")).isEqualTo("user-u1");
    }

    @Test
    void secondRedemption_fails() {
        String uuid = insertUser("u1", Instant.now());

        assertThat(authService.findUserByTempUUID(uuid)).isPresent();
        assertThat(authService.findUserByTempUUID(uuid)).isEmpty();
    }

    @Test
    void expiredUuid_fails() {
        String uuid = insertUser("u1", Instant.now().minus(Duration.ofMinutes(3)));

        assertThat(authService.findUserByTempUUID(uuid)).isEmpty();
    }

    @Test
    void uuidWithoutCreatedAt_fails() {
        String uuid = insertUser("u1", null);

        assertThat(authService.findUserByTempUUID(uuid)).isEmpty();
    }

    @Test
    void unknownUuid_fails_andDoesNotTouchOtherUsers() {
        String uuid = insertUser("u1", Instant.now());

        assertThat(authService.findUserByTempUUID(UUID.randomUUID().toString())).isEmpty();
        Document stored = template.getCollection(COLLECTION).find(new Document("_id", "u1")).first();
        assertThat(stored).isNotNull();
        assertThat(stored.getString("tempUUID")).isEqualTo(uuid);
    }

    @Test
    void concurrentRedemptions_ofSameUuid_yieldExactlyOneSuccess() throws Exception {
        String uuid = insertUser("u1", Instant.now());
        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Optional<User>>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                Callable<Optional<User>> attempt = () -> {
                    start.await();
                    return authService.findUserByTempUUID(uuid);
                };
                futures.add(pool.submit(attempt));
            }
            start.countDown();

            int successes = 0;
            for (Future<Optional<User>> f : futures) {
                if (f.get(30, TimeUnit.SECONDS).isPresent()) successes++;
            }
            assertThat(successes).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void redemptionQuery_usesTempUuidIndex() {
        for (int i = 0; i < 50; i++) {
            insertUser("u" + i, Instant.now());
        }
        Document findAndModify = new Document("findAndModify", COLLECTION)
                .append("query", UserRepositoryImpl.tempUUIDRedemptionQuery(
                        UUID.randomUUID().toString(), Instant.now().minus(Duration.ofMinutes(2))).getQueryObject())
                .append("update", new Document("$unset", new Document("tempUUID", "").append("tempUUIDCreatedAt", "")));

        Document explain = template.getDb().runCommand(
                new Document("explain", findAndModify).append("verbosity", "queryPlanner"));

        String winningPlan = explain.get("queryPlanner", Document.class).get("winningPlan", Document.class).toJson();
        assertThat(winningPlan).contains("\"IXSCAN\"").contains("\"idx_user_temp_uuid\"").doesNotContain("COLLSCAN");
    }

    private String insertUser(String id, Instant tempUUIDCreatedAt) {
        String uuid = UUID.randomUUID().toString();
        Document doc = new Document("_id", id)
                .append("oauthProvider", "x")
                .append("oauthUserId", "oauth-" + id)
                .append("username", "user-" + id)
                .append("blocked", false)
                .append("tempUUID", uuid);
        if (tempUUIDCreatedAt != null) {
            doc.append("tempUUIDCreatedAt", Date.from(tempUUIDCreatedAt));
        }
        template.getCollection(COLLECTION).insertOne(doc);
        return uuid;
    }
}
