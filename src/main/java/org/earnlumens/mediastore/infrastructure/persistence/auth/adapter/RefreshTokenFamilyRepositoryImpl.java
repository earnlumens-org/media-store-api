package org.earnlumens.mediastore.infrastructure.persistence.auth.adapter;

import org.bson.Document;
import org.earnlumens.mediastore.domain.auth.model.RefreshTokenFamily;
import org.earnlumens.mediastore.domain.auth.repository.RefreshTokenFamilyRepository;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Date;
import java.util.Optional;

@Repository
public class RefreshTokenFamilyRepositoryImpl implements RefreshTokenFamilyRepository {

    public static final String COLLECTION = "refresh_token_families";

    private final MongoTemplate mongoTemplate;

    public RefreshTokenFamilyRepositoryImpl(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    @Override
    public void insert(String tenantId, String userId, String familyId, String jti,
                       Instant createdAt, Instant expiresAt) {
        mongoTemplate.getCollection(COLLECTION)
                .insertOne(newFamily(tenantId, userId, familyId, jti, createdAt, expiresAt));
    }

    @Override
    public void insertIfAbsent(String tenantId, String userId, String familyId, String jti,
                               Instant createdAt, Instant expiresAt) {
        Document doc = newFamily(tenantId, userId, familyId, jti, createdAt, expiresAt);
        doc.remove("_id");
        Update update = new Update();
        doc.forEach(update::setOnInsert);
        try {
            mongoTemplate.upsert(Query.query(Criteria.where("_id").is(familyId)), update, COLLECTION);
        } catch (DuplicateKeyException ignored) {
            // A concurrent upsert created it first — exactly the desired end state.
        }
    }

    @Override
    public boolean compareAndRotate(String familyId, String tenantId, String userId,
                                    String expectedJti, String newJti, Instant rotatedAt) {
        Query query = Query.query(Criteria.where("_id").is(familyId)
                .and("tenantId").is(tenantId)
                .and("userId").is(userId)
                .and("currentJti").is(expectedJti)
                .and("revoked").is(false));
        Update update = new Update()
                .set("currentJti", newJti)
                .set("previousJti", expectedJti)
                .set("rotatedAt", Date.from(rotatedAt));
        return mongoTemplate.updateFirst(query, update, COLLECTION).getModifiedCount() == 1;
    }

    @Override
    public Optional<RefreshTokenFamily> findById(String tenantId, String familyId) {
        Query query = Query.query(Criteria.where("_id").is(familyId).and("tenantId").is(tenantId));
        Document doc = mongoTemplate.findOne(query, Document.class, COLLECTION);
        return Optional.ofNullable(doc).map(RefreshTokenFamilyRepositoryImpl::fromDocument);
    }

    @Override
    public void revoke(String familyId, String tenantId, String userId, String reason, Instant revokedAt) {
        Query query = Query.query(Criteria.where("_id").is(familyId)
                .and("tenantId").is(tenantId)
                .and("userId").is(userId)
                .and("revoked").is(false));
        Update update = new Update()
                .set("revoked", true)
                .set("revokedReason", reason)
                .set("revokedAt", Date.from(revokedAt));
        mongoTemplate.updateFirst(query, update, COLLECTION);
    }

    private static Document newFamily(String tenantId, String userId, String familyId, String jti,
                                      Instant createdAt, Instant expiresAt) {
        return new Document("_id", familyId)
                .append("tenantId", tenantId)
                .append("userId", userId)
                .append("currentJti", jti)
                .append("previousJti", null)
                .append("rotatedAt", toDate(createdAt))
                .append("revoked", false)
                .append("revokedReason", null)
                .append("createdAt", toDate(createdAt))
                .append("expiresAt", toDate(expiresAt));
    }

    private static RefreshTokenFamily fromDocument(Document d) {
        return new RefreshTokenFamily(
                d.getString("_id"),
                d.getString("tenantId"),
                d.getString("userId"),
                d.getString("currentJti"),
                d.getString("previousJti"),
                toInstant(d.getDate("rotatedAt")),
                Boolean.TRUE.equals(d.getBoolean("revoked")),
                d.getString("revokedReason"),
                toInstant(d.getDate("createdAt")),
                toInstant(d.getDate("expiresAt")));
    }

    private static Date toDate(Instant instant) {
        return instant == null ? null : Date.from(instant);
    }

    private static Instant toInstant(Date date) {
        return date == null ? null : date.toInstant();
    }
}
