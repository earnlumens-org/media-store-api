package org.earnlumens.mediastore.infrastructure.persistence.payment;

import com.mongodb.client.MongoClient;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import org.bson.BsonDocument;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.earnlumens.mediastore.domain.media.exception.OrderClosingUnavailableException;
import org.earnlumens.mediastore.domain.media.exception.TxHashAlreadyConsumedException;
import org.earnlumens.mediastore.infrastructure.config.CompletedTxHashIndexMigration;
import org.earnlumens.mediastore.infrastructure.persistence.media.entity.OrderEntity;
import org.earnlumens.mediastore.infrastructure.persistence.plan.PlanOrderDocument;
import org.earnlumens.mediastore.support.EmbeddedMongoReplicaSet;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * I-05 / EL-PAY-001 — the write that completes an order, against a real
 * mongod in replica set: uniqueness enforced by the server, refusal to
 * complete without the index, and the write concern that goes over the wire.
 */
class CompletedOrderClosingIntegrationTest {

    private static final String HASH = "3e7d9b".repeat(10) + "0f1e";

    private static EmbeddedMongoReplicaSet mongo;
    private static MongoClient client;
    private static final List<BsonDocument> findAndModifyCommands = new CopyOnWriteArrayList<>();

    private MongoTemplate template;

    @BeforeAll
    static void startMongod() {
        mongo = EmbeddedMongoReplicaSet.start();
        client = mongo.newClient(new CommandListener() {
            @Override
            public void commandStarted(CommandStartedEvent event) {
                if ("findAndModify".equals(event.getCommandName())) {
                    findAndModifyCommands.add(event.getCommand().clone());
                }
            }
        });
    }

    @AfterAll
    static void stopMongod() {
        if (client != null) client.close();
        if (mongo != null) mongo.close();
    }

    @BeforeEach
    void freshDatabase() {
        template = new MongoTemplate(client, "i05c_" + UUID.randomUUID().toString().replace("-", ""));
        findAndModifyCommands.clear();
    }

    @AfterEach
    void dropDatabase() {
        template.getDb().drop();
    }

    private static Class<?> entityOf(String collection) {
        return CompletedTxHashIndex.ORDERS.equals(collection) ? OrderEntity.class : PlanOrderDocument.class;
    }

    private String insert(String collection, String status, String txHash) {
        ObjectId id = new ObjectId();
        template.getCollection(collection).insertOne(new Document("_id", id)
                .append("tenantId", "t").append("status", status).append("stellarTxHash", txHash));
        return id.toHexString();
    }

    private Optional<?> complete(CompletedOrderClosing closing, String collection, String orderId, String txHash) {
        Query query = Query.query(Criteria.where("_id").is(orderId).and("status").is("PROCESSING"));
        Update update = new Update().set("status", "COMPLETED")
                .set("stellarTxHash", CompletedTxHashIndex.canonical(txHash));
        return closing.complete(collection, orderId, query, update, entityOf(collection));
    }

    private String statusOf(String collection, String orderId) {
        return template.getCollection(collection).find(new Document("_id", new ObjectId(orderId)))
                .first().getString("status");
    }

    // ─── uniqueness, decided by the server inside the completing write ───

    @ParameterizedTest
    @ValueSource(strings = {"orders", "plan_orders"})
    void secondOrderWithTheSameHash_isRefusedAsABusinessOutcome_andKeepsItsStatus(String collection) {
        new CompletedTxHashIndexMigration(template).run(null);
        CompletedOrderClosing closing = new CompletedOrderClosing(template, 60);
        String first = insert(collection, "PROCESSING", HASH);
        String second = insert(collection, "PROCESSING", HASH);

        assertThat(complete(closing, collection, first, HASH)).isPresent();

        assertThatThrownBy(() -> complete(closing, collection, second, HASH))
                .isInstanceOf(TxHashAlreadyConsumedException.class);
        assertThat(statusOf(collection, first)).isEqualTo("COMPLETED");
        assertThat(statusOf(collection, second)).isEqualTo("PROCESSING");
        // Retrying gets the same answer: nothing was half-written.
        assertThatThrownBy(() -> complete(closing, collection, second, HASH))
                .isInstanceOf(TxHashAlreadyConsumedException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"orders", "plan_orders"})
    void hashesThatDifferOnlyInCase_areTheSameHash(String collection) {
        new CompletedTxHashIndexMigration(template).run(null);
        CompletedOrderClosing closing = new CompletedOrderClosing(template, 60);
        String first = insert(collection, "PROCESSING", HASH.toUpperCase());
        String second = insert(collection, "PROCESSING", HASH);

        assertThat(complete(closing, collection, first, HASH.toUpperCase())).isPresent();

        assertThatThrownBy(() -> complete(closing, collection, second, HASH))
                .isInstanceOf(TxHashAlreadyConsumedException.class);
        // The completed order stores the canonical form.
        assertThat(template.getCollection(collection).find(new Document("_id", new ObjectId(first)))
                .first().getString("stellarTxHash")).isEqualTo(HASH);
    }

    @Test
    void anOrderThatIsNoLongerInTheExpectedStatus_isAnEmptyResult_notAnError() {
        new CompletedTxHashIndexMigration(template).run(null);
        CompletedOrderClosing closing = new CompletedOrderClosing(template, 60);
        String expired = insert("orders", "EXPIRED", HASH);

        assertThat(complete(closing, "orders", expired, HASH)).isEmpty();
        assertThat(statusOf("orders", expired)).isEqualTo("EXPIRED");
    }

    // ─── closed degradation: no index, no completion ───

    @ParameterizedTest
    @ValueSource(strings = {"orders", "plan_orders"})
    void withoutTheIndex_nothingIsCompleted(String collection) {
        CompletedOrderClosing closing = new CompletedOrderClosing(template, 60);
        String order = insert(collection, "PROCESSING", HASH);

        assertThatThrownBy(() -> complete(closing, collection, order, HASH))
                .isInstanceOf(OrderClosingUnavailableException.class);

        assertThat(statusOf(collection, order)).isEqualTo("PROCESSING");
        assertThat(findAndModifyCommands).isEmpty();
    }

    @Test
    void anIndexOfThatNameWithAnotherDefinition_doesNotCount() {
        template.getCollection("orders").createIndex(new Document("stellarTxHash", 1),
                new com.mongodb.client.model.IndexOptions().name(CompletedTxHashIndex.ORDERS_INDEX));
        CompletedOrderClosing closing = new CompletedOrderClosing(template, 60);
        String order = insert("orders", "PROCESSING", HASH);

        assertThatThrownBy(() -> complete(closing, "orders", order, HASH))
                .isInstanceOf(OrderClosingUnavailableException.class);
        assertThat(statusOf("orders", order)).isEqualTo("PROCESSING");
    }

    @Test
    void droppingTheIndexStopsCompletions_atTheNextCheck_andRecreatingItResumesThem() {
        new CompletedTxHashIndexMigration(template).run(null);
        CompletedOrderClosing recheckEveryTime = new CompletedOrderClosing(template, 0);
        String first = insert("orders", "PROCESSING", HASH);
        String second = insert("orders", "PROCESSING", HASH.replace('3', '4'));
        assertThat(complete(recheckEveryTime, "orders", first, HASH)).isPresent();

        template.getCollection("orders").dropIndex(CompletedTxHashIndex.ORDERS_INDEX);

        assertThatThrownBy(() -> complete(recheckEveryTime, "orders", second, HASH.replace('3', '4')))
                .isInstanceOf(OrderClosingUnavailableException.class);
        assertThat(statusOf("orders", second)).isEqualTo("PROCESSING");

        new CompletedTxHashIndexMigration(template).run(null);

        assertThat(complete(recheckEveryTime, "orders", second, HASH.replace('3', '4'))).isPresent();
    }

    @Test
    void withinTheRecheckInterval_aVerifiedIndexIsNotLookedUpAgain() {
        new CompletedTxHashIndexMigration(template).run(null);
        CompletedOrderClosing closing = new CompletedOrderClosing(template, 3600);
        String first = insert("orders", "PROCESSING", HASH);
        String second = insert("orders", "PROCESSING", HASH.replace('3', '5'));
        assertThat(complete(closing, "orders", first, HASH)).isPresent();

        // Documents the bound of the periodic check: until the interval elapses
        // the last verification stands (the server still enforces whatever exists).
        template.getCollection("orders").dropIndex(CompletedTxHashIndex.ORDERS_INDEX);

        assertThat(complete(closing, "orders", second, HASH.replace('3', '5'))).isPresent();
    }

    // ─── durability: what actually goes over the wire ───

    @ParameterizedTest
    @ValueSource(strings = {"orders", "plan_orders"})
    void theCompletingWrite_isMajorityAcknowledgedAndJournaled(String collection) {
        new CompletedTxHashIndexMigration(template).run(null);
        CompletedOrderClosing closing = new CompletedOrderClosing(template, 60);
        String order = insert(collection, "PROCESSING", HASH);

        assertThat(complete(closing, collection, order, HASH)).isPresent();

        assertThat(findAndModifyCommands).hasSize(1);
        BsonDocument writeConcern = findAndModifyCommands.get(0).getDocument("writeConcern");
        assertThat(writeConcern.getString("w").getValue()).isEqualTo("majority");
        assertThat(writeConcern.getBoolean("j").getValue()).isTrue();
    }

    @Test
    void anotherUniqueIndex_isNotMistakenForAConsumedHash() {
        new CompletedTxHashIndexMigration(template).run(null);
        template.getCollection("orders").createIndex(new Document("memo", 1),
                new com.mongodb.client.model.IndexOptions().name("uq_test_memo").unique(true).sparse(true));
        template.getCollection("orders").insertOne(new Document("status", "PENDING").append("memo", "taken"));
        CompletedOrderClosing closing = new CompletedOrderClosing(template, 60);
        String order = insert("orders", "PROCESSING", HASH);
        Query query = Query.query(Criteria.where("_id").is(order).and("status").is("PROCESSING"));
        Update update = new Update().set("status", "COMPLETED").set("memo", "taken");

        assertThatThrownBy(() -> closing.complete("orders", order, query, update, OrderEntity.class))
                .isNotInstanceOf(TxHashAlreadyConsumedException.class)
                .hasMessageContaining("uq_test_memo");
    }
}
