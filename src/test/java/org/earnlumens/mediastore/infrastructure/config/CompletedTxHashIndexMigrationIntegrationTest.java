package org.earnlumens.mediastore.infrastructure.config;

import com.mongodb.client.MongoClient;
import org.bson.Document;
import org.earnlumens.mediastore.infrastructure.persistence.payment.CompletedTxHashIndex;
import org.earnlumens.mediastore.support.EmbeddedMongoReplicaSet;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * I-05 / EL-PAY-001 — the unique partial index on the tx hash of COMPLETED
 * orders, against a real mongod in replica set.
 */
class CompletedTxHashIndexMigrationIntegrationTest {

    private static final String HASH = "9f2c1a".repeat(10) + "abcd";

    private static EmbeddedMongoReplicaSet mongo;
    private static MongoClient client;

    private MongoTemplate template;
    private CompletedTxHashIndexMigration migration;

    @BeforeAll
    static void startMongod() {
        mongo = EmbeddedMongoReplicaSet.start();
        client = mongo.newClient();
    }

    @AfterAll
    static void stopMongod() {
        if (client != null) client.close();
        if (mongo != null) mongo.close();
    }

    @BeforeEach
    void freshDatabase() {
        template = new MongoTemplate(client, "i05m_" + UUID.randomUUID().toString().replace("-", ""));
        migration = new CompletedTxHashIndexMigration(template);
    }

    @AfterEach
    void dropDatabase() {
        template.getDb().drop();
    }

    private Map<String, Document> indexesByName(String collection) {
        Map<String, Document> byName = new HashMap<>();
        for (Document index : template.getCollection(collection).listIndexes()) {
            byName.put(index.getString("name"), index);
        }
        return byName;
    }

    private void insert(String collection, String status, Object txHash) {
        Document order = new Document("tenantId", "t").append("status", status);
        if (txHash != null) {
            order.append("stellarTxHash", txHash);
        }
        template.getCollection(collection).insertOne(order);
    }

    // ─── precondition (vii): it lives next to the non-unique index ───

    @Test
    void createsBothIndexes_nextToTheExistingNonUniqueOnes_andIsIdempotent() {
        // The indexes production already has on the same key.
        new CoreIndexMigration(template).run(null);
        new PlanOrderIndexMigration(template).run(null);
        assertThat(indexesByName("orders")).containsKey("idx_order_stellar_tx");
        assertThat(indexesByName("plan_orders")).containsKey("idx_plan_order_stellar_tx");

        migration.run(null);
        migration.run(null);

        for (String collection : CompletedTxHashIndex.collections()) {
            Map<String, Document> indexes = indexesByName(collection);
            Document unique = indexes.get(CompletedTxHashIndex.nameFor(collection));
            assertThat(unique).as("unique index on %s", collection).isNotNull();
            assertThat(unique.getBoolean("unique")).isTrue();
            assertThat(unique.get("key", Document.class)).isEqualTo(new Document("stellarTxHash", 1));
            assertThat(unique.get("partialFilterExpression", Document.class)).isEqualTo(
                    new Document("status", "COMPLETED").append("stellarTxHash", new Document("$type", "string")));
            assertThat(CompletedTxHashIndex.matches(collection, unique)).isTrue();
        }
        // The lookup indexes are untouched and still not unique.
        assertThat(indexesByName("orders").get("idx_order_stellar_tx").getBoolean("unique", false)).isFalse();
        assertThat(indexesByName("plan_orders").get("idx_plan_order_stellar_tx").getBoolean("unique", false)).isFalse();
    }

    // ─── what the index constrains and what it leaves alone ───

    @ParameterizedTest
    @ValueSource(strings = {"orders", "plan_orders"})
    void constrainsOnlyCompletedOrdersWithAStringHash(String collection) {
        migration.run(null);

        insert(collection, "COMPLETED", HASH);
        // Same hash in any other status: prepared, in flight, failed, expired.
        for (String status : new String[] {"PENDING", "PROCESSING", "FAILED", "EXPIRED", "REFUNDED"}) {
            insert(collection, status, HASH);
        }
        // COMPLETED without a hash is outside the constraint (an anomaly, not a duplicate).
        insert(collection, "COMPLETED", null);
        insert(collection, "COMPLETED", null);

        assertThatThrownBy(() -> insert(collection, "COMPLETED", HASH))
                .isInstanceOf(com.mongodb.MongoWriteException.class)
                .hasMessageContaining(CompletedTxHashIndex.nameFor(collection));
        assertThat(template.getCollection(collection).countDocuments(
                new Document("status", "COMPLETED").append("stellarTxHash", HASH))).isEqualTo(1);
    }

    @Test
    void theSameHashMayCompleteOnceInEachCollection() {
        migration.run(null);

        insert("orders", "COMPLETED", HASH);

        assertThatCode(() -> insert("plan_orders", "COMPLETED", HASH)).doesNotThrowAnyException();
    }

    // ─── failures are visible: startup does not continue ───

    @ParameterizedTest
    @ValueSource(strings = {"orders", "plan_orders"})
    void failsStartup_whenTwoCompletedOrdersAlreadyShareAHash(String collection) {
        insert(collection, "COMPLETED", HASH);
        insert(collection, "COMPLETED", HASH);

        assertThatThrownBy(() -> migration.run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(CompletedTxHashIndex.nameFor(collection))
                .hasMessageContaining("two COMPLETED orders already share a stellarTxHash");
        assertThat(indexesByName(collection)).doesNotContainKey(CompletedTxHashIndex.nameFor(collection));
    }

    @Test
    void duplicatesOutsideTheConstraintDoNotBlockTheMigration() {
        insert("orders", "COMPLETED", HASH);
        insert("orders", "FAILED", HASH);
        insert("orders", "EXPIRED", HASH);
        insert("plan_orders", "FAILED", HASH);
        insert("plan_orders", "PROCESSING", HASH);

        assertThatCode(() -> migration.run(null)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"orders", "plan_orders"})
    void failsStartup_whenAnIndexOfThatNameHasAnotherDefinition(String collection) {
        template.getCollection(collection).createIndex(new Document("stellarTxHash", 1),
                new com.mongodb.client.model.IndexOptions()
                        .name(CompletedTxHashIndex.nameFor(collection))
                        .unique(true)
                        .partialFilterExpression(new Document("status", "COMPLETED")));

        assertThatThrownBy(() -> migration.run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("different definition");
    }
}
