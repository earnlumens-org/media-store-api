package org.earnlumens.mediastore.infrastructure.config;

import com.mongodb.client.model.IndexOptions;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;

/**
 * Creates the {@code users.tempUUID} index used by the login redemption
 * ({@code UserRepositoryImpl.consumeTempUUID}, SECURITY-TODO.md §5).
 * <p>
 * Unlike {@link CoreIndexMigration} it never blocks startup: redemption is
 * already single-use via {@code findAndModify}, so this index only buys
 * performance and a conflict in Atlas must not take login down.
 */
@Component
public class AuthIndexMigration implements ApplicationRunner {

    static final String COLLECTION = "users";
    static final String INDEX_NAME = "idx_user_temp_uuid";
    static final Document KEYS = new Document("tempUUID", 1);
    static final Document PARTIAL_FILTER = new Document("tempUUID", new Document("$type", "string"));

    private static final Logger logger = LoggerFactory.getLogger(AuthIndexMigration.class);

    private final MongoTemplate mongoTemplate;

    public AuthIndexMigration(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            mongoTemplate.getCollection(COLLECTION).createIndex(KEYS,
                    new IndexOptions().name(INDEX_NAME).unique(true).partialFilterExpression(PARTIAL_FILTER));
            logger.info("[AuthIndexMigration] Ensured index {} on {}", INDEX_NAME, COLLECTION);
        } catch (Exception e) {
            logger.error("[AuthIndexMigration] Failed to ensure index {} on {}: {}",
                    INDEX_NAME, COLLECTION, e.getMessage(), e);
        }
    }
}
