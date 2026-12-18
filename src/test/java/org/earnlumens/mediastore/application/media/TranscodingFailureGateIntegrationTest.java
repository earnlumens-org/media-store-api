package org.earnlumens.mediastore.application.media;

import org.bson.Document;
import org.earnlumens.mediastore.domain.media.model.Asset;
import org.earnlumens.mediastore.domain.media.model.AssetStatus;
import org.earnlumens.mediastore.domain.media.model.Entry;
import org.earnlumens.mediastore.domain.media.model.EntryStatus;
import org.earnlumens.mediastore.domain.media.model.EntryType;
import org.earnlumens.mediastore.domain.media.model.MediaKind;
import org.earnlumens.mediastore.domain.media.model.MediaVisibility;
import org.earnlumens.mediastore.domain.media.model.TranscodingJob;
import org.earnlumens.mediastore.domain.media.model.TranscodingJobStatus;
import org.earnlumens.mediastore.domain.media.repository.AssetRepository;
import org.earnlumens.mediastore.domain.media.repository.EntryRepository;
import org.earnlumens.mediastore.domain.media.repository.TranscodingJobRepository;
import org.earnlumens.mediastore.domain.user.model.User;
import org.earnlumens.mediastore.infrastructure.security.jwt.JwtUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/**
 * I-03 / INC-01 — publication gate for a VIDEO whose transcoding failed.
 *
 * <p>Full application context against an ephemeral mongod: the security
 * filter chain, the controller, {@link EntryUploadService},
 * {@link ModerationJobService}, {@link TranscodingJobService} and the
 * repositories are the real ones. Nothing is mocked: the gate reads the
 * transcoding jobs the real services wrote. A test double of
 * {@code TranscodingJobService} hid that the gate never saw a terminal job.
 *
 * <p>Every publish goes through {@code PATCH /api/entries/{id}/status}, as
 * the creator's "Publish" button does.
 */
@SpringBootTest
@ActiveProfiles("test")
class TranscodingFailureGateIntegrationTest {

    private static final String TENANT = "earnlumens";

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private FilterChainProxy springSecurityFilterChain;
    @Autowired
    private JwtUtils jwtUtils;
    @Autowired
    private EntryRepository entryRepository;
    @Autowired
    private AssetRepository assetRepository;
    @Autowired
    private TranscodingJobRepository jobRepository;
    @Autowired
    private TranscodingJobService transcodingJobService;
    @Autowired
    private ModerationJobService moderationJobService;
    @Autowired
    private MongoTemplate mongoTemplate;

    private final ObjectMapper json = new ObjectMapper();
    private MockMvc mockMvc;
    private String creator;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(springSecurityFilterChain)
                .build();
        creator = "i03-creator-" + UUID.randomUUID();
    }

    // ─── fixtures ──────────────────────────────────────────────

    /** A moderation-approved VIDEO whose file is still waiting for its encode. */
    private String approvedVideo() {
        Entry entry = new Entry();
        entry.setTenantId(TENANT);
        entry.setUserId(creator);
        entry.setTitle("I-03 gate");
        entry.setType(EntryType.VIDEO);
        entry.setStatus(EntryStatus.APPROVED);
        entry.setVisibility(MediaVisibility.PUBLIC);
        String id = entryRepository.save(entry).getId();
        fullAsset(id, "video.mp4");
        return id;
    }

    private Asset fullAsset(String entryId, String fileName) {
        Asset asset = new Asset();
        asset.setTenantId(TENANT);
        asset.setEntryId(entryId);
        asset.setR2Key("private/media/" + entryId + "/full/" + UUID.randomUUID() + "-" + fileName);
        asset.setContentType("video/mp4");
        asset.setFileName(fileName);
        asset.setKind(MediaKind.FULL);
        asset.setStatus(AssetStatus.UPLOADED);
        return assetRepository.save(asset);
    }

    private MockHttpServletResponse publish(String entryId) throws Exception {
        User user = new User();
        user.setOauthUserId(creator);
        user.setUsername(creator);
        user.setDisplayName(creator);
        user.setOauthProvider("x");
        return mockMvc.perform(patch("/api/entries/" + entryId + "/status")
                        .header("Authorization", "Bearer " + jwtUtils.generateJwtToken(user))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"PUBLISHED\"}"))
                .andReturn().getResponse();
    }

    private void assertRefused(MockHttpServletResponse response, int status, String error) throws Exception {
        assertEquals(status, response.getStatus(), response.getContentAsString());
        assertEquals(error, json.readTree(response.getContentAsString()).path("error").asString());
    }

    /** The transcoding jobs of the entry as stored, oldest first. */
    private List<Document> storedJobs(String entryId) {
        List<Document> jobs = new ArrayList<>();
        mongoTemplate.getCollection("transcoding_jobs")
                .find(new Document("entryId", entryId))
                .sort(new Document("createdAt", 1))
                .into(jobs);
        return jobs;
    }

    private static String idOf(Document job) {
        return job.getObjectId("_id").toHexString();
    }

    private EntryStatus storedStatus(String entryId) {
        return entryRepository.findByTenantIdAndId(TENANT, entryId).orElseThrow().getStatus();
    }

    private AssetStatus storedAssetStatus(String assetId, String entryId) {
        return assetRepository.findByTenantIdAndEntryId(TENANT, entryId).stream()
                .filter(a -> a.getId().equals(assetId))
                .findFirst().orElseThrow().getStatus();
    }

    /** First publish attempt: the pipeline enqueues the encode and the publish waits for it. */
    private String startEncode(String entryId) throws Exception {
        assertRefused(publish(entryId), 409, "TRANSCODING_IN_PROGRESS");
        List<Document> jobs = storedJobs(entryId);
        assertEquals(1, jobs.size());
        assertEquals("PENDING", jobs.get(0).getString("status"));
        return idOf(jobs.get(0));
    }

    /** The worker reports failure until the retries are exhausted, as in INC-01. */
    private void failUntilDead(String jobId) {
        for (int attempt = 0; attempt <= transcodingJobService.getMaxRetries(); attempt++) {
            transcodingJobService.failJob(TENANT, jobId, "ffmpeg: out of memory");
        }
    }

    private void assertNotPublished(String entryId) {
        Entry stored = entryRepository.findByTenantIdAndId(TENANT, entryId).orElseThrow();
        assertEquals(EntryStatus.APPROVED, stored.getStatus());
        assertNull(stored.getPublishedAt());
    }

    // ─── the INC-01 sequence ───────────────────────────────────

    @Test
    void inc01_encodeDiesAfterWorkerFailures_publishIsRefusedAndNothingIsRequeued() throws Exception {
        String entryId = approvedVideo();
        String assetId = assetRepository.findByTenantIdAndEntryId(TENANT, entryId).get(0).getId();
        String jobId = startEncode(entryId);

        failUntilDead(jobId);

        assertEquals("DEAD", storedJobs(entryId).get(0).getString("status"));
        assertEquals(AssetStatus.FAILED, storedAssetStatus(assetId, entryId));

        assertRefused(publish(entryId), 400, "TRANSCODING_FAILED");
        assertRefused(publish(entryId), 400, "TRANSCODING_FAILED");

        assertNotPublished(entryId);
        assertEquals(1, storedJobs(entryId).size());
        // What Creator Studio reads as transcodingStatus is unchanged: only an
        // encode in flight shows there.
        assertTrue(transcodingJobService.findLatestByTenantIdAndEntryId(TENANT, entryId).isEmpty());
    }

    @Test
    void encodeDeadLetteredByTheWatchdog_publishIsRefused() throws Exception {
        String entryId = approvedVideo();
        String jobId = startEncode(entryId);

        TranscodingJob stale = jobRepository.findByTenantIdAndId(TENANT, jobId).orElseThrow();
        stale.setStatus(TranscodingJobStatus.PROCESSING);
        stale.setRetryCount(stale.getMaxRetries());
        transcodingJobService.handleStaleJob(jobRepository.save(stale));

        assertEquals("DEAD", storedJobs(entryId).get(0).getString("status"));
        assertRefused(publish(entryId), 400, "TRANSCODING_FAILED");
        assertNotPublished(entryId);
        assertEquals(1, storedJobs(entryId).size());
    }

    // ─── no second job for a file that already had its encode ──

    @ParameterizedTest
    @EnumSource(value = TranscodingJobStatus.class, names = {"DEAD", "FAILED"})
    void failedJobWhoseAssetIsStillUploaded_isNotRequeued_andPublishIsRefused(TranscodingJobStatus failed)
            throws Exception {
        String entryId = approvedVideo();
        Asset asset = assetRepository.findByTenantIdAndEntryId(TENANT, entryId).get(0);
        TranscodingJob job = new TranscodingJob();
        job.setTenantId(TENANT);
        job.setEntryId(entryId);
        job.setAssetId(asset.getId());
        job.setSourceR2Key(asset.getR2Key());
        job.setStatus(failed);
        job.setRetryCount(3);
        job.setMaxRetries(3);
        jobRepository.save(job);

        assertRefused(publish(entryId), 400, "TRANSCODING_FAILED");
        // The moderation approval runs the same pipeline.
        moderationJobService.ensurePostApprovalMediaPipeline(TENANT,
                entryRepository.findByTenantIdAndId(TENANT, entryId).orElseThrow());

        assertNotPublished(entryId);
        List<Document> jobs = storedJobs(entryId);
        assertEquals(1, jobs.size());
        assertEquals(failed.name(), jobs.get(0).getString("status"));
    }

    // ─── what must keep working ────────────────────────────────

    @Test
    void encodeCompleted_publishSucceeds() throws Exception {
        String entryId = approvedVideo();
        String jobId = startEncode(entryId);

        assertTrue(transcodingJobService.completeJob(TENANT, jobId,
                "private/media/" + TENANT + "/" + entryId + "/hls", 60, 1920, 1080).isPresent());

        assertEquals(204, publish(entryId).getStatus());
        assertEquals(EntryStatus.PUBLISHED, storedStatus(entryId));
        assertEquals(1, storedJobs(entryId).size());
    }

    @Test
    void newFileAfterAFailedEncode_getsItsOwnJob_andPublishesOnceEncoded() throws Exception {
        String entryId = approvedVideo();
        failUntilDead(startEncode(entryId));
        assertRefused(publish(entryId), 400, "TRANSCODING_FAILED");

        // The creator took the entry back to draft, uploaded another file and
        // moderation approved it again.
        Asset replacement = fullAsset(entryId, "smaller.mp4");

        assertRefused(publish(entryId), 409, "TRANSCODING_IN_PROGRESS");
        List<Document> jobs = storedJobs(entryId);
        assertEquals(2, jobs.size());
        assertEquals("DEAD", jobs.get(0).getString("status"));
        assertEquals(replacement.getId(), jobs.get(1).getString("assetId"));
        assertEquals("PENDING", jobs.get(1).getString("status"));

        assertTrue(transcodingJobService.completeJob(TENANT, idOf(jobs.get(1)),
                "private/media/" + TENANT + "/" + entryId + "/hls", 60, 1920, 1080).isPresent());

        assertEquals(204, publish(entryId).getStatus());
        assertEquals(EntryStatus.PUBLISHED, storedStatus(entryId));
        assertEquals(2, storedJobs(entryId).size());
    }
}
