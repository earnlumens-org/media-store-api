package org.earnlumens.mediastore.infrastructure.persistence.payment;

import com.mongodb.ClientSessionOptions;
import com.mongodb.MongoException;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.earnlumens.mediastore.domain.media.exception.OrderClosingUnavailableException;
import org.earnlumens.mediastore.domain.media.exception.TxHashAlreadyConsumedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.support.PersistenceExceptionTranslator;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * The single write that turns an order COMPLETED, for {@code orders} and
 * {@code plan_orders} (EL-PAY-001).
 *
 * <ul>
 *   <li><b>Uniqueness.</b> The write is a {@code findAndModify} on one
 *       document; the unique partial index {@link CompletedTxHashIndex}
 *       makes the server reject it when another COMPLETED order holds the
 *       same hash. The rejection is reported as
 *       {@link TxHashAlreadyConsumedException} — a business outcome, never a
 *       generic error.</li>
 *   <li><b>Closed degradation.</b> If that index is missing, or cannot be
 *       checked, nothing is completed
 *       ({@link OrderClosingUnavailableException}). By default the index is
 *       looked up before every completion; with
 *       {@code mediastore.payments.tx-hash-index-recheck-seconds} a positive
 *       verification is reused for that long, which bounds how long
 *       completions could continue after the index is dropped.</li>
 *   <li><b>Durability.</b> The write is acknowledged by a majority and
 *       journaled, whatever the connection string says.</li>
 * </ul>
 */
@Component
public class CompletedOrderClosing {

    private static final Logger logger = LoggerFactory.getLogger(CompletedOrderClosing.class);

    /** Stable log markers for alerting. */
    public static final String INDEX_MISSING_MARKER = "TX_HASH_UNIQUE_INDEX_UNAVAILABLE";

    static final WriteConcern CLOSING_WRITE_CONCERN = WriteConcern.MAJORITY.withJournal(true);

    private static final FindAndModifyOptions RETURN_NEW = FindAndModifyOptions.options().returnNew(true);
    private static final int DUPLICATE_KEY = 11000;

    private final MongoTemplate mongoTemplate;
    private final MongoTemplate closingTemplate;
    private final long recheckNanos;
    private final Map<String, Long> verifiedAt = new ConcurrentHashMap<>();

    public CompletedOrderClosing(MongoTemplate mongoTemplate,
                                 @Value("${mediastore.payments.tx-hash-index-recheck-seconds:0}")
                                 long recheckSeconds) {
        this.mongoTemplate = mongoTemplate;
        this.closingTemplate = new MongoTemplate(
                new WriteConcernDatabaseFactory(mongoTemplate.getMongoDatabaseFactory(), CLOSING_WRITE_CONCERN),
                mongoTemplate.getConverter());
        this.recheckNanos = TimeUnit.SECONDS.toNanos(Math.max(0, recheckSeconds));
    }

    /**
     * Completes the order matched by {@code query} with {@code update}.
     *
     * @return the completed document, or empty when no document matched
     *         (the order is no longer in the expected status)
     * @throws TxHashAlreadyConsumedException   another COMPLETED order holds the hash
     * @throws OrderClosingUnavailableException the unique index is missing or unverifiable
     */
    public <T> Optional<T> complete(String collection, String orderId, Query query, Update update,
                                    Class<T> entityClass) {
        requireUniqueIndex(collection);
        try {
            return Optional.ofNullable(
                    closingTemplate.findAndModify(query, update, RETURN_NEW, entityClass, collection));
        } catch (DuplicateKeyException e) {
            throw translateDuplicate(collection, orderId, e);
        } catch (MongoException e) {
            if (e.getCode() == DUPLICATE_KEY) {
                throw translateDuplicate(collection, orderId, e);
            }
            throw e;
        }
    }

    private RuntimeException translateDuplicate(String collection, String orderId, RuntimeException e) {
        String message = String.valueOf(e.getMessage());
        if (message.contains(CompletedTxHashIndex.nameFor(collection))) {
            return new TxHashAlreadyConsumedException(collection, orderId, e);
        }
        return e; // some other unique index: not ours to interpret
    }

    /**
     * Verifies that the unique index is in place (reusing a positive result
     * for the configured interval, none by default). A failed or impossible
     * verification refuses the completion.
     */
    void requireUniqueIndex(String collection) {
        Long last = verifiedAt.get(collection);
        long now = System.nanoTime();
        if (last != null && now - last < recheckNanos) {
            return;
        }
        boolean present;
        try {
            present = false;
            for (Document index : mongoTemplate.getCollection(collection).listIndexes()) {
                if (CompletedTxHashIndex.matches(collection, index)) {
                    present = true;
                    break;
                }
            }
        } catch (RuntimeException e) {
            verifiedAt.remove(collection);
            logger.error("{} — cannot verify index {} on {}: {}", INDEX_MISSING_MARKER,
                    CompletedTxHashIndex.nameFor(collection), collection, e.getMessage());
            throw new OrderClosingUnavailableException(collection, "the unique tx-hash index could not be verified");
        }
        if (!present) {
            verifiedAt.remove(collection);
            logger.error("{} — index {} is missing on {}: orders will not be completed until it exists",
                    INDEX_MISSING_MARKER, CompletedTxHashIndex.nameFor(collection), collection);
            throw new OrderClosingUnavailableException(collection, "the unique tx-hash index is missing");
        }
        verifiedAt.put(collection, now);
    }

    /** Same database, with every write acknowledged at the given write concern. */
    private static final class WriteConcernDatabaseFactory implements MongoDatabaseFactory {

        private final MongoDatabaseFactory delegate;
        private final WriteConcern writeConcern;

        WriteConcernDatabaseFactory(MongoDatabaseFactory delegate, WriteConcern writeConcern) {
            this.delegate = delegate;
            this.writeConcern = writeConcern;
        }

        @Override
        public MongoDatabase getMongoDatabase() throws DataAccessException {
            return delegate.getMongoDatabase().withWriteConcern(writeConcern);
        }

        @Override
        public MongoDatabase getMongoDatabase(String dbName) throws DataAccessException {
            return delegate.getMongoDatabase(dbName).withWriteConcern(writeConcern);
        }

        @Override
        public PersistenceExceptionTranslator getExceptionTranslator() {
            return delegate.getExceptionTranslator();
        }

        @Override
        public ClientSession getSession(ClientSessionOptions options) {
            return delegate.getSession(options);
        }

        @Override
        public MongoDatabaseFactory withSession(ClientSession session) {
            return new WriteConcernDatabaseFactory(delegate.withSession(session), writeConcern);
        }
    }
}
