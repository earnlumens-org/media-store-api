package org.earnlumens.mediastore.infrastructure.config;

import com.mongodb.MongoException;
import org.earnlumens.mediastore.infrastructure.persistence.payment.CompletedTxHashIndex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;

/**
 * Startup migration for the unique partial index on {@code stellarTxHash} of
 * COMPLETED orders, in {@code orders} and {@code plan_orders} (EL-PAY-001).
 * <p>
 * {@code createIndex} is a no-op when the identical index exists, so the
 * migration is idempotent. It <b>fails startup</b>, for both collections,
 * when the index cannot be created:
 * <ul>
 *   <li>two COMPLETED orders already share a hash — the duplicates have to be
 *       looked at by a person before the constraint can exist;</li>
 *   <li>an index with the same name or keys but a different definition is
 *       already there;</li>
 *   <li>the server rejects it for any other reason.</li>
 * </ul>
 * Running without the index is not an option the service offers: the code
 * that completes orders refuses to do so when the index is missing.
 */
@Component
public class CompletedTxHashIndexMigration implements ApplicationRunner {

    private static final Logger logger = LoggerFactory.getLogger(CompletedTxHashIndexMigration.class);

    private static final int DUPLICATE_KEY = 11000;
    private static final int INDEX_OPTIONS_CONFLICT = 85;
    private static final int INDEX_KEY_SPECS_CONFLICT = 86;

    private final MongoTemplate mongoTemplate;

    public CompletedTxHashIndexMigration(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    @Override
    public void run(ApplicationArguments args) {
        for (String collection : CompletedTxHashIndex.collections()) {
            ensureIndex(collection);
        }
    }

    private void ensureIndex(String collection) {
        String name = CompletedTxHashIndex.nameFor(collection);
        try {
            mongoTemplate.getCollection(collection)
                    .createIndex(CompletedTxHashIndex.keys(), CompletedTxHashIndex.options(collection));
            logger.info("[CompletedTxHashIndexMigration] Ensured index {} on {}", name, collection);
        } catch (MongoException e) {
            // Not only MongoCommandException: a failed unique build arrives as
            // the driver's own DuplicateKeyException.
            String reason = switch (e.getCode()) {
                case DUPLICATE_KEY -> "two COMPLETED orders already share a stellarTxHash";
                case INDEX_OPTIONS_CONFLICT, INDEX_KEY_SPECS_CONFLICT ->
                        "an index with the same name or keys but a different definition already exists";
                default -> "the server rejected the index";
            };
            throw new IllegalStateException(String.format(
                    "[CompletedTxHashIndexMigration] Cannot create index %s on %s: %s (code %d). "
                            + "Refusing to continue startup; resolve it manually and restart.",
                    name, collection, reason, e.getCode()), e);
        }
    }
}
