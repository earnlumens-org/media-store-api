package org.earnlumens.mediastore.infrastructure.config;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.MongoWriteException;
import de.flapdoodle.embed.mongo.commands.ServerAddress;
import de.flapdoodle.embed.mongo.distribution.Version;
import de.flapdoodle.embed.mongo.transitions.Mongod;
import de.flapdoodle.embed.mongo.transitions.RunningMongodProcess;
import de.flapdoodle.reverse.TransitionWalker;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.util.ArrayList;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuthIndexMigrationIntegrationTest {

    private static TransitionWalker.ReachedState<RunningMongodProcess> mongod;
    private static MongoClient client;

    private MongoTemplate template;
    private AuthIndexMigration migration;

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
        template = new MongoTemplate(client, "auth_" + UUID.randomUUID().toString().replace("-", ""));
        migration = new AuthIndexMigration(template);
    }

    @AfterEach
    void dropDatabase() {
        template.getDb().drop();
    }

    @Test
    void createsUniquePartialIndexAndIsIdempotent() {
        migration.run(null);
        migration.run(null);

        Document index = users().listIndexes().into(new ArrayList<>()).stream()
                .filter(d -> "idx_user_temp_uuid".equals(d.getString("name")))
                .findFirst().orElseThrow();
        assertThat(index.get("key", Document.class)).isEqualTo(new Document("tempUUID", 1));
        assertThat(index.getBoolean("unique")).isTrue();
        assertThat(index.get("partialFilterExpression", Document.class))
                .isEqualTo(new Document("tempUUID", new Document("$type", "string")));
        assertThat(users().listIndexes().into(new ArrayList<>())).hasSize(2);
    }

    @Test
    void onlyStringTempUUIDsAreUnique() {
        migration.run(null);
        users().insertOne(new Document("username", "a"));
        users().insertOne(new Document("username", "b"));
        users().insertOne(new Document("username", "c").append("tempUUID", null));
        users().insertOne(new Document("username", "d").append("tempUUID", null));
        users().insertOne(new Document("username", "e").append("tempUUID", "dup"));

        assertThatThrownBy(() -> users().insertOne(new Document("username", "f").append("tempUUID", "dup")))
                .isInstanceOf(MongoWriteException.class);
    }

    private MongoCollection<Document> users() {
        return template.getCollection("users");
    }
}
