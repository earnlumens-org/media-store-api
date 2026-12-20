package org.earnlumens.mediastore.infrastructure.persistence.media.adapter;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.Optional;

/**
 * Atomic claim of a job for dispatch, shared by {@code transcoding_jobs},
 * {@code moderation_jobs} and {@code thumbnail_jobs} (EL-CON-001).
 *
 * <p>A dispatcher must own a job before it starts a worker for it. The claim
 * is one conditional write, {@code PENDING → DISPATCHED}: of any number of
 * dispatchers looking at the same job, the database lets exactly one through.
 * The scheduler lock in front of the dispatchers is a lease that can lapse
 * mid-cycle and fails open; it narrows the race but cannot close it.
 *
 * <p>The claim stamps {@code dispatchedAt} and {@code lastHeartbeat} with the
 * same instant. {@code lastHeartbeat} is what the watchdogs look at, so a job
 * that is claimed and then abandoned (the instance died, or the claim could
 * not be given back) is recovered after the heartbeat timeout like any other
 * silent job. {@code dispatchedAt} identifies the claim: giving it back is
 * conditional on it, so a dispatcher that fails late cannot undo a claim that
 * someone else has taken since.
 *
 * <p>Once the worker has been started the claim is confirmed, which moves
 * {@code lastHeartbeat} to that instant: the worker's heartbeat timeout
 * counts from when it was started, not from the claim, however long the
 * dispatch took.
 *
 * <p>Driver-level on purpose, like {@link ModerationJobRepositoryImpl}: the
 * {@code _id} filter matches both an {@code ObjectId} and a legacy
 * {@code String}.
 */
final class JobDispatchClaim {

    private static final String PENDING = "PENDING";
    private static final String DISPATCHED = "DISPATCHED";

    private JobDispatchClaim() {
    }

    /**
     * {@code PENDING → DISPATCHED}, if and only if the job is still PENDING.
     *
     * @return the job as stored after the claim, or empty when there was nothing to claim
     */
    static Optional<Document> claim(MongoTemplate mongoTemplate, String collection,
                                    String tenantId, String jobId, LocalDateTime claimedAt) {
        if (jobId == null || claimedAt == null) {
            return Optional.empty();
        }
        Date at = toStoredDate(mongoTemplate, claimedAt);
        Bson filter = Filters.and(
                ModerationJobRepositoryImpl.idFilter(jobId),
                Filters.eq("tenantId", tenantId),
                Filters.eq("status", PENDING));
        Bson update = Updates.combine(
                Updates.set("status", DISPATCHED),
                Updates.set("dispatchedAt", at),
                Updates.set("lastHeartbeat", at),
                Updates.set("updatedAt", at));
        return Optional.ofNullable(mongoTemplate.getCollection(collection).findOneAndUpdate(
                filter, update, new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER)));
    }

    /**
     * {@code DISPATCHED → PENDING}, if and only if the job still carries the
     * claim taken at {@code claimedAt}. Costs no retry: nothing was started.
     *
     * @return whether the claim was given back
     */
    static boolean release(MongoTemplate mongoTemplate, String collection,
                           String tenantId, String jobId, LocalDateTime claimedAt) {
        if (jobId == null || claimedAt == null) {
            return false;
        }
        Bson filter = Filters.and(
                ModerationJobRepositoryImpl.idFilter(jobId),
                Filters.eq("tenantId", tenantId),
                Filters.eq("status", DISPATCHED),
                Filters.eq("dispatchedAt", toStoredDate(mongoTemplate, claimedAt)));
        Bson update = Updates.combine(
                Updates.set("status", PENDING),
                Updates.unset("dispatchedAt"),
                Updates.unset("lastHeartbeat"),
                Updates.set("updatedAt", toStoredDate(mongoTemplate, LocalDateTime.now())));
        return mongoTemplate.getCollection(collection).updateOne(filter, update).getModifiedCount() == 1;
    }

    /**
     * The worker has been started: moves {@code lastHeartbeat} to
     * {@code startedAt}, if and only if the job still carries the claim taken
     * at {@code claimedAt}. Leaves {@code dispatchedAt}, the claim's identity.
     *
     * @return whether the job still carried the claim
     */
    static boolean confirm(MongoTemplate mongoTemplate, String collection,
                           String tenantId, String jobId, LocalDateTime claimedAt, LocalDateTime startedAt) {
        if (jobId == null || claimedAt == null || startedAt == null) {
            return false;
        }
        Date at = toStoredDate(mongoTemplate, startedAt);
        Bson filter = Filters.and(
                ModerationJobRepositoryImpl.idFilter(jobId),
                Filters.eq("tenantId", tenantId),
                Filters.eq("status", DISPATCHED),
                Filters.eq("dispatchedAt", toStoredDate(mongoTemplate, claimedAt)));
        Bson update = Updates.combine(
                Updates.set("lastHeartbeat", at),
                Updates.set("updatedAt", at));
        return mongoTemplate.getCollection(collection).updateOne(filter, update).getMatchedCount() == 1;
    }

    /**
     * Same LocalDateTime→Date encoding Spring Data applies to the entities' own
     * fields. Truncated to what the database keeps, so the instant written by
     * the claim and the one compared on release are the same value.
     */
    private static Date toStoredDate(MongoTemplate mongoTemplate, LocalDateTime value) {
        return mongoTemplate.getConverter().getConversionService()
                .convert(value.truncatedTo(ChronoUnit.MILLIS), Date.class);
    }
}
