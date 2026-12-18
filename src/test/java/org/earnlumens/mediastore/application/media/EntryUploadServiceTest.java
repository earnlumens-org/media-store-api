package org.earnlumens.mediastore.application.media;

import org.earnlumens.mediastore.domain.media.dto.request.CreateEntryRequest;
import org.earnlumens.mediastore.domain.media.dto.request.FinalizeUploadRequest;
import org.earnlumens.mediastore.domain.media.dto.request.InitUploadRequest;
import org.earnlumens.mediastore.domain.media.dto.request.UpdateEntryStatusRequest;
import org.earnlumens.mediastore.domain.media.dto.response.CreateEntryResponse;
import org.earnlumens.mediastore.domain.media.dto.response.FinalizeUploadResponse;
import org.earnlumens.mediastore.domain.media.dto.response.InitUploadResponse;
import org.earnlumens.mediastore.domain.media.model.Asset;
import org.earnlumens.mediastore.domain.media.model.AssetStatus;
import org.earnlumens.mediastore.domain.media.model.Entry;
import org.earnlumens.mediastore.domain.media.model.EntryStatus;
import org.earnlumens.mediastore.domain.media.model.EntryType;
import org.earnlumens.mediastore.domain.media.model.MediaKind;
import org.earnlumens.mediastore.domain.media.model.MediaVisibility;
import org.earnlumens.mediastore.domain.media.model.ModerationJob;
import org.earnlumens.mediastore.domain.media.model.ModerationJobStatus;
import org.earnlumens.mediastore.domain.media.model.TranscodingJob;
import org.earnlumens.mediastore.domain.media.model.UploadSession;
import org.earnlumens.mediastore.domain.media.repository.AssetRepository;
import org.earnlumens.mediastore.domain.media.repository.EntryRepository;
import org.earnlumens.mediastore.domain.media.repository.OrderRepository;
import org.earnlumens.mediastore.domain.media.repository.UploadSessionRepository;
import org.earnlumens.mediastore.domain.user.repository.UserRepository;
import org.earnlumens.mediastore.application.user.UserBadgeService;
import org.earnlumens.mediastore.infrastructure.config.PlatformConfig;
import org.earnlumens.mediastore.infrastructure.r2.R2PresignedUrlService;
import org.earnlumens.mediastore.infrastructure.r2.R2StorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;

import java.math.BigDecimal;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link EntryUploadService}.
 */
class EntryUploadServiceTest {

    private static final String TENANT = "earnlumens";
    private static final String USER_ID = "user-123";
    private static final String OTHER_USER = "user-other";
    private static final String ENTRY_ID = "entry-abc";
    private static final String SELLER_WALLET = "GBCDEFGHIJKLMNOPQRSTUVWXYZ234567ABCDEFGHIJKLMNOPQRSTUVWX";
    private static final String PLATFORM_WALLET = "GPLATFORMWALLET234567ABCDEFGHIJKLMNOPQRSTUVWXYZ2345672";

    private EntryRepository entryRepository;
    private AssetRepository assetRepository;
    private UserRepository userRepository;
    private OrderRepository orderRepository;
    private R2PresignedUrlService r2PresignedUrlService;
    private R2StorageService r2StorageService;
    private UploadSessionRepository uploadSessionRepository;
    private PlatformConfig platformConfig;
    private TranscodingJobService transcodingJobService;
    private ModerationJobService moderationJobService;
    private UserBadgeService userBadgeService;
    private org.earnlumens.mediastore.application.payment.StellarTransactionService stellarTransactionService;
    private ContentVersionService contentVersionService;
    private EntryUploadService service;

    @BeforeEach
    void setUp() {
        entryRepository = mock(EntryRepository.class);
        assetRepository = mock(AssetRepository.class);
        userRepository = mock(UserRepository.class);
        orderRepository = mock(OrderRepository.class);
        r2PresignedUrlService = mock(R2PresignedUrlService.class);
        r2StorageService = mock(R2StorageService.class);
        uploadSessionRepository = mock(UploadSessionRepository.class);
        when(uploadSessionRepository.save(any(UploadSession.class))).thenAnswer(inv -> inv.getArgument(0));
        transcodingJobService = mock(TranscodingJobService.class);
        moderationJobService = mock(ModerationJobService.class);
        userBadgeService = mock(UserBadgeService.class);
        platformConfig = new PlatformConfig();
        platformConfig.setWallet(PLATFORM_WALLET);
        platformConfig.setFeePercent(new BigDecimal("10.00"));
        stellarTransactionService = mock(org.earnlumens.mediastore.application.payment.StellarTransactionService.class);
        when(stellarTransactionService.isAccountActive(any())).thenReturn(true);
        contentVersionService = new ContentVersionService(entryRepository, assetRepository, mock(ThumbnailJobService.class));
        service = new EntryUploadService(entryRepository, assetRepository, userRepository, orderRepository, mock(org.earnlumens.mediastore.domain.media.repository.CollectionRepository.class), r2PresignedUrlService, r2StorageService, uploadSessionRepository, platformConfig, transcodingJobService, moderationJobService, userBadgeService, stellarTransactionService, mock(ContentFingerprintService.class), mock(OriginalAttributionService.class), contentVersionService, 20, 10);
        when(userRepository.findAllById(any())).thenReturn(java.util.List.of());
        when(transcodingJobService.getMaxRetries()).thenReturn(3);
        when(transcodingJobService.createJob(any(TranscodingJob.class)))
                .thenAnswer(inv -> { TranscodingJob j = inv.getArgument(0); j.setId("job-1"); return j; });
        when(moderationJobService.getMaxRetries()).thenReturn(2);
        when(moderationJobService.createJob(any(ModerationJob.class)))
                .thenAnswer(inv -> { ModerationJob j = inv.getArgument(0); j.setId("mod-job-1"); return j; });
        when(moderationJobService.findActiveByTenantIdAndEntryId(anyString(), anyString()))
                .thenReturn(Optional.empty());
        // Abuse prevention: default to 0 entries today and 0 in review
        when(entryRepository.countByTenantIdAndUserIdAndCreatedAtAfter(anyString(), anyString(), any()))
                .thenReturn(0L);
        when(entryRepository.countByTenantIdAndUserIdAndStatus(anyString(), anyString(), any()))
                .thenReturn(0L);
    }

    private Entry draftEntry() {
        Entry e = new Entry();
        e.setId(ENTRY_ID);
        e.setTenantId(TENANT);
        e.setUserId(USER_ID);
        e.setTitle("My Video");
        e.setType(EntryType.VIDEO);
        e.setStatus(EntryStatus.DRAFT);
        e.setVisibility(MediaVisibility.PRIVATE);
        return e;
    }

    /** Stubs an upload session + matching R2 HEAD so finalize succeeds. */
    private void stubSession(String uploadId, String r2Key, String contentType,
                             String fileName, String kind, long sizeBytes) {
        UploadSession s = new UploadSession();
        s.setId(uploadId);
        s.setTenantId(TENANT);
        s.setUserId(USER_ID);
        s.setEntryId(ENTRY_ID);
        s.setKind(kind);
        s.setR2Key(r2Key);
        s.setContentType(contentType);
        s.setFileName(fileName);
        s.setExpectedSizeBytes(sizeBytes);
        when(uploadSessionRepository.findByIdAndTenantId(uploadId, TENANT))
                .thenReturn(Optional.of(s));
        when(r2StorageService.headObject(r2Key))
                .thenReturn(Optional.of(HeadObjectResponse.builder().contentLength(sizeBytes).build()));
    }

    // ─── createEntry ───────────────────────────────────────────

    @Test
    void createEntry_savesDraftEntry() {
        when(entryRepository.save(any(Entry.class))).thenAnswer(invocation -> {
            Entry e = invocation.getArgument(0);
            e.setId(ENTRY_ID);
            return e;
        });

        CreateEntryRequest request = new CreateEntryRequest(
                "My Video", "A description", null, "VIDEO", true, new BigDecimal("10.5"), null, null, SELLER_WALLET, null, null, null, null, null);

        CreateEntryResponse response = service.createEntry(TENANT, USER_ID, request);

        assertNotNull(response);
        assertEquals(ENTRY_ID, response.id());
        assertEquals("My Video", response.title());
        assertEquals("VIDEO", response.type());
        assertEquals("DRAFT", response.status());

        verify(entryRepository).save(any(Entry.class));
    }

    @Test
    void createEntry_setsCorrectDefaults() {
        when(entryRepository.save(any(Entry.class))).thenAnswer(invocation -> {
            Entry e = invocation.getArgument(0);
            e.setId(ENTRY_ID);
            // Verify defaults were set before save
            assertEquals(EntryStatus.DRAFT, e.getStatus());
            assertEquals(MediaVisibility.PRIVATE, e.getVisibility());
            assertEquals(TENANT, e.getTenantId());
            assertEquals(USER_ID, e.getUserId());
            return e;
        });

        CreateEntryRequest request = new CreateEntryRequest(
                "Track", null, null, "AUDIO", false, null, null, null, null, null, null, null, null, null);

        service.createEntry(TENANT, USER_ID, request);

        verify(entryRepository).save(any(Entry.class));
    }

    @Test
    void createEntry_invalidType_throwsException() {
        CreateEntryRequest request = new CreateEntryRequest(
                "Bad", null, null, "INVALID_TYPE", false, null, null, null, null, null, null, null, null, null);

        assertThrows(IllegalArgumentException.class,
                () -> service.createEntry(TENANT, USER_ID, request));

        verify(entryRepository, never()).save(any());
    }

    // ─── §0.0 P30-2 (CAP-84): M…, C… and W… are never a seller wallet ───

    @ParameterizedTest
    @MethodSource("org.earnlumens.mediastore.application.payment.StellarAddressTypeRejectionTest#nonAccountAddresses")
    void createEntry_paid_rejectsNonAccountStellarAddresses(String address) {
        CreateEntryRequest request = new CreateEntryRequest(
                "My Video", "A description", null, "VIDEO", true, new BigDecimal("10.5"), null, null, address, null, null, null, null, null);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.createEntry(TENANT, USER_ID, request));

        assertEquals("Invalid Stellar public key", e.getMessage());
        verify(stellarTransactionService, never()).isAccountActive(any());
        verify(entryRepository, never()).save(any());
    }

    @ParameterizedTest
    @MethodSource("org.earnlumens.mediastore.application.payment.StellarAddressTypeRejectionTest#nonAccountAddresses")
    void updateMetadata_switchToPaid_rejectsNonAccountStellarAddresses(String address) {
        Entry entry = draftEntry();
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(entry));
        var request = new org.earnlumens.mediastore.domain.media.dto.request.UpdateEntryMetadataRequest(
                null, null, true, new BigDecimal("5"), null, null, address, null, null, null, null, null);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.updateEntryMetadata(TENANT, USER_ID, ENTRY_ID, request));

        assertEquals("Invalid Stellar public key", e.getMessage());
        assertNull(entry.getSellerWallet());
        verify(stellarTransactionService, never()).isAccountActive(any());
        verify(entryRepository, never()).save(any());
    }

    // ─── initUpload ────────────────────────────────────────────

    @Test
    void initUpload_ownerGetsPresignedUrl() {
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID))
                .thenReturn(Optional.of(draftEntry()));
        when(r2PresignedUrlService.generatePresignedPutUrl(anyString(), eq("video/mp4"), any()))
                .thenReturn("https://r2.example.com/presigned");

        InitUploadRequest request = new InitUploadRequest(
                ENTRY_ID, "video.mp4", "video/mp4", "FULL", 1024L);

        Optional<InitUploadResponse> result = service.initUpload(TENANT, USER_ID, request);

        assertTrue(result.isPresent());
        InitUploadResponse resp = result.get();
        assertNotNull(resp.uploadId());
        assertEquals("https://r2.example.com/presigned", resp.presignedUrl());
        assertTrue(resp.r2Key().startsWith("private/media/" + ENTRY_ID + "/full/"));
        assertTrue(resp.r2Key().endsWith("-video.mp4"));
    }

    @Test
    void initUpload_nonOwner_returnsEmpty() {
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID))
                .thenReturn(Optional.of(draftEntry()));

        InitUploadRequest request = new InitUploadRequest(
                ENTRY_ID, "video.mp4", "video/mp4", "FULL", 1024L);

        Optional<InitUploadResponse> result = service.initUpload(TENANT, OTHER_USER, request);

        assertTrue(result.isEmpty());
        verifyNoInteractions(r2PresignedUrlService);
    }

    @Test
    void initUpload_entryNotFound_returnsEmpty() {
        when(entryRepository.findByTenantIdAndId(TENANT, "no-entry"))
                .thenReturn(Optional.empty());

        InitUploadRequest request = new InitUploadRequest(
                "no-entry", "file.pdf", "application/pdf", "FULL", 512L);

        Optional<InitUploadResponse> result = service.initUpload(TENANT, USER_ID, request);

        assertTrue(result.isEmpty());
        verifyNoInteractions(r2PresignedUrlService);
    }

    @Test
    void initUpload_thumbnailKind_usesCorrectPath() {
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID))
                .thenReturn(Optional.of(draftEntry()));
        when(r2PresignedUrlService.generatePresignedPutUrl(anyString(), eq("image/png"), any()))
                .thenReturn("https://r2.example.com/presigned");

        InitUploadRequest request = new InitUploadRequest(
                ENTRY_ID, "thumb.png", "image/png", "THUMBNAIL", 256L);

        Optional<InitUploadResponse> result = service.initUpload(TENANT, USER_ID, request);

        assertTrue(result.isPresent());
        assertTrue(result.get().r2Key().contains("/thumbnail/"));
    }

    // ─── finalizeUpload ────────────────────────────────────────

    @Test
    void finalizeUpload_ownerPersistsAsset() {
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID))
                .thenReturn(Optional.of(draftEntry()));
        when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));
        when(assetRepository.save(any(Asset.class))).thenAnswer(invocation -> {
            Asset a = invocation.getArgument(0);
            a.setId("asset-001");
            return a;
        });
        stubSession("upload-id", "private/media/entry-abc/full/uuid-video.mp4",
                "video/mp4", "video.mp4", "FULL", 1024L);

        FinalizeUploadRequest request = new FinalizeUploadRequest(
                "upload-id", ENTRY_ID, "private/media/entry-abc/full/uuid-video.mp4",
                "video/mp4", "video.mp4", 1024L, "FULL",
                1920, 1080, 120, null, null, 68267L);

        Optional<FinalizeUploadResponse> result = service.finalizeUpload(TENANT, USER_ID, request);

        assertTrue(result.isPresent());
        assertEquals("asset-001", result.get().assetId());
        // VIDEO FULL assets start as UPLOADED (pending transcoding after moderation)
        assertEquals("UPLOADED", result.get().status());
        verify(assetRepository).save(any(Asset.class));
        // Transcoding is deferred until moderation approval
        verify(transcodingJobService, never()).createJob(any(TranscodingJob.class));
    }

    @Test
    void finalizeUpload_nonOwner_returnsEmpty() {
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID))
                .thenReturn(Optional.of(draftEntry()));

        FinalizeUploadRequest request = new FinalizeUploadRequest(
                "upload-id", ENTRY_ID, "r2key", "video/mp4", "v.mp4", 100L, "FULL",
                null, null, null, null, null, null);

        Optional<FinalizeUploadResponse> result = service.finalizeUpload(TENANT, OTHER_USER, request);

        assertTrue(result.isEmpty());
        verify(assetRepository, never()).save(any());
    }

    @Test
    void finalizeUpload_setsCorrectAssetFields() {
        Entry entry = draftEntry();
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID))
                .thenReturn(Optional.of(entry));
        when(entryRepository.save(any(Entry.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(assetRepository.save(any(Asset.class))).thenAnswer(invocation -> {
            Asset a = invocation.getArgument(0);
            a.setId("asset-002");
            assertEquals(TENANT, a.getTenantId());
            assertEquals(ENTRY_ID, a.getEntryId());
            assertEquals("image/jpeg", a.getContentType());
            assertEquals("thumb.jpg", a.getFileName());
            assertEquals(AssetStatus.READY, a.getStatus());
            return a;
        });
        stubSession("uid", "public/media/entry-abc/thumbnail/uuid-thumb.jpg",
                "image/jpeg", "thumb.jpg", "THUMBNAIL", 50L);

        FinalizeUploadRequest request = new FinalizeUploadRequest(
                "uid", ENTRY_ID, "r2key", "image/jpeg", "thumb.jpg", 50L, "THUMBNAIL",
                800, 600, null, null, null, null);

        service.finalizeUpload(TENANT, USER_ID, request);

        verify(assetRepository).save(any(Asset.class));
    }

    // ─── updateEntryStatus ─────────────────────────────────────

    @Test
    void updateStatus_draftToInReview_succeeds_and_createsModerationJob() {
        Entry draft = draftEntry();
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID))
                .thenReturn(Optional.of(draft));
        when(entryRepository.save(any(Entry.class))).thenAnswer(invocation -> invocation.getArgument(0));

        Asset fullAsset = new Asset();
        fullAsset.setR2Key("tenants/earnlumens/entries/entry-abc/full/video.mp4");
        when(assetRepository.findByTenantIdAndEntryIdAndKindAndStatus(
                TENANT, ENTRY_ID, MediaKind.FULL, AssetStatus.UPLOADED))
                .thenReturn(Optional.of(fullAsset));

        boolean result = service.updateEntryStatus(
                TENANT, USER_ID, ENTRY_ID, new UpdateEntryStatusRequest("IN_REVIEW"));

        assertTrue(result);
        verify(entryRepository).save(any(Entry.class));
        verify(moderationJobService).createJob(argThat(job -> {
            assertEquals(TENANT, job.getTenantId());
            assertEquals(ENTRY_ID, job.getEntryId());
            assertEquals("tenants/earnlumens/entries/entry-abc/full/video.mp4", job.getSourceR2Key());
            assertEquals(ModerationJobStatus.PENDING, job.getStatus());
            return true;
        }));
    }

    @Test
    void updateStatus_draftToInReview_skipsModeration_whenActiveJobExists() {
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID))
                .thenReturn(Optional.of(draftEntry()));
        when(entryRepository.save(any(Entry.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(moderationJobService.findActiveByTenantIdAndEntryId(TENANT, ENTRY_ID))
                .thenReturn(Optional.of(new ModerationJob()));

        boolean result = service.updateEntryStatus(
                TENANT, USER_ID, ENTRY_ID, new UpdateEntryStatusRequest("IN_REVIEW"));

        assertTrue(result);
        verify(moderationJobService, never()).createJob(any());
    }

    @Test
    void updateStatus_draftToPublished_fails() {
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID))
                .thenReturn(Optional.of(draftEntry()));

        boolean result = service.updateEntryStatus(
                TENANT, USER_ID, ENTRY_ID, new UpdateEntryStatusRequest("PUBLISHED"));

        assertFalse(result);
        verify(entryRepository, never()).save(any());
    }

    @Test
    void updateStatus_nonOwner_fails() {
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID))
                .thenReturn(Optional.of(draftEntry()));

        boolean result = service.updateEntryStatus(
                TENANT, OTHER_USER, ENTRY_ID, new UpdateEntryStatusRequest("IN_REVIEW"));

        assertFalse(result);
        verify(entryRepository, never()).save(any());
    }

    @Test
    void updateStatus_entryNotFound_fails() {
        when(entryRepository.findByTenantIdAndId(TENANT, "no-entry"))
                .thenReturn(Optional.empty());

        boolean result = service.updateEntryStatus(
                TENANT, USER_ID, "no-entry", new UpdateEntryStatusRequest("IN_REVIEW"));

        assertFalse(result);
    }

    // EL-SEC-001: the moderation verdict is never the creator's to give.
    @Test
    void updateStatus_inReviewToApproved_isRefused() {
        Entry inReview = draftEntry();
        inReview.setStatus(EntryStatus.IN_REVIEW);
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID))
                .thenReturn(Optional.of(inReview));
        when(entryRepository.save(any(Entry.class))).thenAnswer(invocation -> invocation.getArgument(0));

        boolean result = service.updateEntryStatus(
                TENANT, USER_ID, ENTRY_ID, new UpdateEntryStatusRequest("APPROVED"));

        assertFalse(result);
        assertEquals(EntryStatus.IN_REVIEW, inReview.getStatus());
        verify(entryRepository, never()).save(any());
    }

    @Test
    void updateStatus_publishedToAnything_fails() {
        Entry published = draftEntry();
        published.setStatus(EntryStatus.PUBLISHED);
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID))
                .thenReturn(Optional.of(published));

        boolean result = service.updateEntryStatus(
                TENANT, USER_ID, ENTRY_ID, new UpdateEntryStatusRequest("DRAFT"));

        assertFalse(result);
        verify(entryRepository, never()).save(any());
    }

    // ─── Abuse prevention ──────────────────────────────────────

    @Test
    void createEntry_dailyLimitReached_throws() {
        when(entryRepository.countByTenantIdAndUserIdAndCreatedAtAfter(anyString(), anyString(), any()))
                .thenReturn(20L);

        CreateEntryRequest request = new CreateEntryRequest(
                "Spam Entry", null, null, "VIDEO", false, null, null, null, null, null, null, null, null, null);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.createEntry(TENANT, USER_ID, request));
        assertEquals("DAILY_ENTRY_LIMIT_REACHED", ex.getMessage());
        verify(entryRepository, never()).save(any());
    }

    @Test
    void createEntry_belowDailyLimit_succeeds() {
        when(entryRepository.countByTenantIdAndUserIdAndCreatedAtAfter(anyString(), anyString(), any()))
                .thenReturn(19L);
        when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> {
            Entry e = inv.getArgument(0); e.setId(ENTRY_ID); return e;
        });

        CreateEntryRequest request = new CreateEntryRequest(
                "OK Entry", null, null, "AUDIO", false, null, null, null, null, null, null, null, null, null);

        CreateEntryResponse response = service.createEntry(TENANT, USER_ID, request);
        assertNotNull(response);
        verify(entryRepository).save(any());
    }

    @Test
    void updateStatus_inReviewBurstLimit_throws() {
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID))
                .thenReturn(Optional.of(draftEntry()));
        when(entryRepository.countByTenantIdAndUserIdAndStatus(TENANT, USER_ID, EntryStatus.IN_REVIEW))
                .thenReturn(10L);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.updateEntryStatus(TENANT, USER_ID, ENTRY_ID, new UpdateEntryStatusRequest("IN_REVIEW")));
        assertEquals("TOO_MANY_PENDING_REVIEWS", ex.getMessage());
        verify(entryRepository, never()).save(any());
    }

    @Test
    void updateStatus_belowBurstLimit_succeeds() {
        Entry draft = draftEntry();
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID))
                .thenReturn(Optional.of(draft));
        when(entryRepository.countByTenantIdAndUserIdAndStatus(TENANT, USER_ID, EntryStatus.IN_REVIEW))
                .thenReturn(9L);
        when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));

        Asset fullAsset = new Asset();
        fullAsset.setR2Key("tenants/earnlumens/entries/entry-abc/full/video.mp4");
        when(assetRepository.findByTenantIdAndEntryIdAndKindAndStatus(
                TENANT, ENTRY_ID, MediaKind.FULL, AssetStatus.UPLOADED))
                .thenReturn(Optional.of(fullAsset));

        boolean result = service.updateEntryStatus(
                TENANT, USER_ID, ENTRY_ID, new UpdateEntryStatusRequest("IN_REVIEW"));

        assertTrue(result);
        verify(entryRepository).save(any());
    }

    // ─── finalizeUpload: transcoding ───────────────────────────

    @Test
    void finalizeUpload_videoFull_defersTranscoding() {
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID))
                .thenReturn(Optional.of(draftEntry()));
        when(assetRepository.save(any(Asset.class))).thenAnswer(invocation -> {
            Asset a = invocation.getArgument(0);
            a.setId("asset-v1");
            assertEquals(AssetStatus.UPLOADED, a.getStatus());
            return a;
        });
        when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));
        stubSession("uid", "private/media/entry-abc/full/uuid-video.mp4",
                "video/mp4", "video.mp4", "FULL", 50_000_000L);

        FinalizeUploadRequest request = new FinalizeUploadRequest(
                "uid", ENTRY_ID, "private/media/entry-abc/full/uuid-video.mp4",
                "video/mp4", "video.mp4", 50_000_000L, "FULL",
                1920, 1080, 300, null, null, null);

        Optional<FinalizeUploadResponse> result = service.finalizeUpload(TENANT, USER_ID, request);

        assertTrue(result.isPresent());
        assertEquals("UPLOADED", result.get().status());

        // Transcoding is deferred until after moderation approval
        verify(transcodingJobService, never()).createJob(any());
    }

    @Test
    void finalizeUpload_audioFull_noTranscodingJob() {
        Entry audioEntry = draftEntry();
        audioEntry.setType(EntryType.AUDIO);
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID))
                .thenReturn(Optional.of(audioEntry));
        when(assetRepository.save(any(Asset.class))).thenAnswer(invocation -> {
            Asset a = invocation.getArgument(0);
            a.setId("asset-a1");
            return a;
        });
        when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));
        stubSession("uid", "private/media/entry-abc/full/uuid-track.mp3",
                "audio/mpeg", "track.mp3", "FULL", 5_000_000L);

        FinalizeUploadRequest request = new FinalizeUploadRequest(
                "uid", ENTRY_ID, "private/media/entry-abc/full/uuid-track.mp3",
                "audio/mpeg", "track.mp3", 5_000_000L, "FULL",
                null, null, 180, null, null, null);

        Optional<FinalizeUploadResponse> result = service.finalizeUpload(TENANT, USER_ID, request);

        assertTrue(result.isPresent());
        assertEquals("READY", result.get().status());
        verify(transcodingJobService, never()).createJob(any());
    }

    @Test
    void finalizeUpload_imageFull_noTranscodingJob() {
        Entry imageEntry = draftEntry();
        imageEntry.setType(EntryType.IMAGE);
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID))
                .thenReturn(Optional.of(imageEntry));
        when(assetRepository.save(any(Asset.class))).thenAnswer(invocation -> {
            Asset a = invocation.getArgument(0);
            a.setId("asset-i1");
            return a;
        });
        stubSession("uid", "private/media/entry-abc/full/uuid-photo.jpg",
                "image/jpeg", "photo.jpg", "FULL", 2_000_000L);

        FinalizeUploadRequest request = new FinalizeUploadRequest(
                "uid", ENTRY_ID, "private/media/entry-abc/full/uuid-photo.jpg",
                "image/jpeg", "photo.jpg", 2_000_000L, "FULL",
                3840, 2160, null, null, null, null);

        Optional<FinalizeUploadResponse> result = service.finalizeUpload(TENANT, USER_ID, request);

        assertTrue(result.isPresent());
        assertEquals("READY", result.get().status());
        verify(transcodingJobService, never()).createJob(any());
    }

    @Test
    void finalizeUpload_videoThumbnail_noTranscodingJob() {
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID))
                .thenReturn(Optional.of(draftEntry()));
        when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));
        when(assetRepository.save(any(Asset.class))).thenAnswer(invocation -> {
            Asset a = invocation.getArgument(0);
            a.setId("asset-t1");
            assertEquals(AssetStatus.READY, a.getStatus());
            return a;
        });
        stubSession("uid", "public/media/entry-abc/thumbnail/uuid-thumb.jpg",
                "image/jpeg", "thumb.jpg", "THUMBNAIL", 50_000L);

        FinalizeUploadRequest request = new FinalizeUploadRequest(
                "uid", ENTRY_ID, "public/media/entry-abc/thumbnail/uuid-thumb.jpg",
                "image/jpeg", "thumb.jpg", 50_000L, "THUMBNAIL",
                800, 450, null, null, null, null);

        Optional<FinalizeUploadResponse> result = service.finalizeUpload(TENANT, USER_ID, request);

        assertTrue(result.isPresent());
        assertEquals("READY", result.get().status());
        verify(transcodingJobService, never()).createJob(any());
    }

    // ─── N9: pending-version staging on published entries ──────

    private void stubReadyFullAsset() {
        Asset full = new Asset();
        full.setId("asset-full");
        full.setR2Key("private/media/entry-abc/full/uuid-img.jpg");
        full.setContentType("image/jpeg");
        full.setFileName("img.jpg");
        full.setKind(MediaKind.FULL);
        full.setStatus(AssetStatus.READY);
        when(assetRepository.findByTenantIdAndEntryIdAndKindAndStatus(TENANT, ENTRY_ID, MediaKind.FULL, AssetStatus.UPLOADED))
                .thenReturn(Optional.empty());
        when(assetRepository.findByTenantIdAndEntryIdAndKindAndStatus(TENANT, ENTRY_ID, MediaKind.FULL, AssetStatus.READY))
                .thenReturn(Optional.of(full));
    }

    private Entry publishedEntry() {
        Entry e = draftEntry();
        e.setStatus(EntryStatus.PUBLISHED);
        e.setType(EntryType.IMAGE);
        e.setDescription("Approved description");
        e.setThumbnailR2Key("public/media/entry-abc/thumbnail/old.jpg");
        return e;
    }

    private org.earnlumens.mediastore.domain.media.dto.request.UpdateEntryMetadataRequest titleEdit(String title) {
        return new org.earnlumens.mediastore.domain.media.dto.request.UpdateEntryMetadataRequest(
                title, null, null, null, null, null, null, null, null, null, null, null);
    }

    @Test
    void updateMetadata_published_stagesEditKeepsLiveFieldsAndStatus_createsPendingVersionJob() {
        Entry entry = publishedEntry();
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(entry));
        when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));
        stubReadyFullAsset();

        assertTrue(service.updateEntryMetadata(TENANT, USER_ID, ENTRY_ID, titleEdit("New title")));

        assertEquals("My Video", entry.getTitle());
        assertEquals(EntryStatus.PUBLISHED, entry.getStatus());
        assertTrue(entry.getStatusHistory().isEmpty());
        assertNotNull(entry.getPendingVersion());
        assertEquals("New title", entry.getPendingVersion().getTitle());
        assertEquals("mod-job-1", entry.getPendingVersion().getModerationJobId());

        org.mockito.ArgumentCaptor<ModerationJob> job = org.mockito.ArgumentCaptor.forClass(ModerationJob.class);
        verify(moderationJobService).createJob(job.capture());
        assertEquals(org.earnlumens.mediastore.domain.media.model.ModerationScope.PENDING_VERSION, job.getValue().getScope());
        assertEquals("New title", job.getValue().getEntryTitle());
        assertEquals("Approved description", job.getValue().getEntryDescription());
    }

    @Test
    void updateMetadata_published_secondEditCancelsActiveJobAndKeepsOneSlot() {
        Entry entry = publishedEntry();
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(entry));
        when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));
        stubReadyFullAsset();

        service.updateEntryMetadata(TENANT, USER_ID, ENTRY_ID, titleEdit("First"));

        ModerationJob active = new ModerationJob();
        active.setId("mod-job-1");
        active.setStatus(ModerationJobStatus.DISPATCHED);
        // The first job is active when the second edit arrives; after cancellation nothing is active.
        when(moderationJobService.findActiveByTenantIdAndEntryId(TENANT, ENTRY_ID))
                .thenReturn(Optional.of(active))
                .thenReturn(Optional.empty());

        service.updateEntryMetadata(TENANT, USER_ID, ENTRY_ID, titleEdit("Second"));

        verify(moderationJobService).cancelJob(eq(active), anyString());
        verify(moderationJobService, times(2)).createJob(any(ModerationJob.class));
        assertEquals("Second", entry.getPendingVersion().getTitle());
        assertEquals("My Video", entry.getTitle());
        assertEquals(EntryStatus.PUBLISHED, entry.getStatus());
    }

    @Test
    void updateMetadata_published_priceChangeAppliesDirectlyWithoutModeration() {
        Entry entry = publishedEntry();
        entry.setPaid(true);
        entry.setSellerWallet(SELLER_WALLET);
        entry.setPriceXlm(new BigDecimal("5"));
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(entry));
        when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));

        var req = new org.earnlumens.mediastore.domain.media.dto.request.UpdateEntryMetadataRequest(
                null, null, true, new BigDecimal("9"), null, "XLM", null, null, null, null, null, null);
        assertTrue(service.updateEntryMetadata(TENANT, USER_ID, ENTRY_ID, req));

        assertEquals(new BigDecimal("9"), entry.getPriceXlm());
        assertNull(entry.getPendingVersion());
        assertEquals(EntryStatus.PUBLISHED, entry.getStatus());
        verify(moderationJobService, never()).createJob(any());
    }

    @Test
    void updateMetadata_draft_stillWritesLiveDocumentDirectly() {
        Entry entry = draftEntry();
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(entry));
        when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));

        assertTrue(service.updateEntryMetadata(TENANT, USER_ID, ENTRY_ID, titleEdit("Draft title")));

        assertEquals("Draft title", entry.getTitle());
        assertNull(entry.getPendingVersion());
        assertEquals(EntryStatus.DRAFT, entry.getStatus());
        verify(moderationJobService, never()).createJob(any());
    }

    @Test
    void updateMetadata_approved_stillGoesBackToInReviewLive() {
        Entry entry = draftEntry();
        entry.setStatus(EntryStatus.APPROVED);
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(entry));
        when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));
        stubReadyFullAsset();

        assertTrue(service.updateEntryMetadata(TENANT, USER_ID, ENTRY_ID, titleEdit("Edited")));

        assertEquals("Edited", entry.getTitle());
        assertEquals(EntryStatus.IN_REVIEW, entry.getStatus());
        assertNull(entry.getPendingVersion());
    }

    @Test
    void updateMetadata_blockedEntry_isRefused() {
        Entry entry = publishedEntry();
        entry.setModerationBlock(new org.earnlumens.mediastore.domain.media.model.ModerationBlock(
                "case", "illegal", "mod", java.time.LocalDateTime.now()));
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(entry));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.updateEntryMetadata(TENANT, USER_ID, ENTRY_ID, titleEdit("x")));
        assertEquals("CONTENT_BLOCKED", ex.getMessage());
        verify(entryRepository, never()).save(any());
    }

    @Test
    void updateStatus_blockedEntry_cannotBeMovedByCreator() {
        Entry entry = publishedEntry();
        entry.setStatus(EntryStatus.SUSPENDED);
        entry.setModerationBlock(new org.earnlumens.mediastore.domain.media.model.ModerationBlock(
                "case", "illegal", "mod", java.time.LocalDateTime.now()));
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(entry));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.updateEntryStatus(TENANT, USER_ID, ENTRY_ID, new UpdateEntryStatusRequest("PUBLISHED")));
        assertEquals("CONTENT_BLOCKED", ex.getMessage());
        assertEquals(EntryStatus.SUSPENDED, entry.getStatus());
    }

    @Test
    void finalizeUpload_publishedThumbnail_isStagedNotAppliedLive() {
        Entry entry = publishedEntry();
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(entry));
        when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));
        when(assetRepository.save(any(Asset.class))).thenAnswer(inv -> {
            Asset a = inv.getArgument(0);
            a.setId("asset-t2");
            return a;
        });
        stubReadyFullAsset();
        stubSession("uid2", "public/media/entry-abc/thumbnail/uuid-new.jpg",
                "image/jpeg", "new.jpg", "THUMBNAIL", 40_000L);

        FinalizeUploadRequest request = new FinalizeUploadRequest(
                "uid2", ENTRY_ID, "public/media/entry-abc/thumbnail/uuid-new.jpg",
                "image/jpeg", "new.jpg", 40_000L, "THUMBNAIL",
                800, 450, null, null, null, null);

        Optional<FinalizeUploadResponse> result = service.finalizeUpload(TENANT, USER_ID, request);

        assertTrue(result.isPresent());
        assertEquals("public/media/entry-abc/thumbnail/old.jpg", entry.getThumbnailR2Key());
        assertEquals(EntryStatus.PUBLISHED, entry.getStatus());
        assertTrue(entry.getStatusHistory().isEmpty());
        assertNotNull(entry.getPendingVersion());
        assertEquals("public/media/entry-abc/thumbnail/uuid-new.jpg", entry.getPendingVersion().getThumbnailR2Key());

        org.mockito.ArgumentCaptor<ModerationJob> job = org.mockito.ArgumentCaptor.forClass(ModerationJob.class);
        verify(moderationJobService).createJob(job.capture());
        assertEquals(org.earnlumens.mediastore.domain.media.model.ModerationScope.PENDING_VERSION, job.getValue().getScope());
        assertEquals("public/media/entry-abc/thumbnail/uuid-new.jpg", job.getValue().getThumbnailR2Key());
    }

    @Test
    void finalizeUpload_draftThumbnail_stillAppliesLive() {
        Entry entry = draftEntry();
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(entry));
        when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));
        when(assetRepository.save(any(Asset.class))).thenAnswer(inv -> {
            Asset a = inv.getArgument(0);
            a.setId("asset-t3");
            return a;
        });
        stubSession("uid3", "public/media/entry-abc/thumbnail/uuid-d.jpg",
                "image/jpeg", "d.jpg", "THUMBNAIL", 40_000L);

        service.finalizeUpload(TENANT, USER_ID, new FinalizeUploadRequest(
                "uid3", ENTRY_ID, "public/media/entry-abc/thumbnail/uuid-d.jpg",
                "image/jpeg", "d.jpg", 40_000L, "THUMBNAIL",
                800, 450, null, null, null, null));

        assertEquals("public/media/entry-abc/thumbnail/uuid-d.jpg", entry.getThumbnailR2Key());
        assertNull(entry.getPendingVersion());
        verify(moderationJobService, never()).createJob(any());
    }

    // ─── H8 gate: the FULL file is immutable once the entry left DRAFT ───

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = EntryStatus.class,
            names = {"IN_REVIEW", "APPROVED", "PUBLISHED", "UNLISTED", "SUSPENDED", "ARCHIVED", "DELETED"})
    void h8_initUploadFull_outsideDraft_is409_andCreatesNothing(EntryStatus status) {
        Entry e = draftEntry();
        e.setStatus(status);
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(e));

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> service.initUpload(
                TENANT, USER_ID, new InitUploadRequest(ENTRY_ID, "video.mp4", "video/mp4", "FULL", 1024L)));

        assertEquals(EntryUploadService.FULL_ASSET_LOCKED, ex.getMessage());
        verifyNoInteractions(r2PresignedUrlService, r2StorageService);
        verify(uploadSessionRepository, never()).save(any());
        verify(assetRepository, never()).save(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = EntryStatus.class, names = {"DRAFT", "REJECTED"})
    void h8_initUploadFull_inDraftOrRejected_neverPublished_stillWorks(EntryStatus status) {
        Entry e = draftEntry();
        e.setStatus(status);
        e.setPublishedAt(null);
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(e));
        when(r2PresignedUrlService.generatePresignedPutUrl(anyString(), eq("video/mp4"), any()))
                .thenReturn("https://r2.example.com/presigned");

        assertTrue(service.initUpload(TENANT, USER_ID,
                new InitUploadRequest(ENTRY_ID, "video.mp4", "video/mp4", "FULL", 1024L)).isPresent());
    }

    /**
     * L2 closes the H8 gap: a sold entry that moderation sends back to
     * {@code REJECTED}, or that the creator re-drafts from
     * {@code SUSPENDED/ARCHIVED/DELETED}, must not be able to swap the file
     * buyers paid for. {@code publishedAt} is the "was ever on sale" marker.
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = EntryStatus.class, names = {"DRAFT", "REJECTED"})
    void h8_initUploadFull_inDraftOrRejected_butOncePublished_is409(EntryStatus status) {
        Entry e = draftEntry();
        e.setStatus(status);
        e.setPublishedAt(java.time.LocalDateTime.now().minusDays(3));
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(e));

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> service.initUpload(
                TENANT, USER_ID, new InitUploadRequest(ENTRY_ID, "video.mp4", "video/mp4", "FULL", 1024L)));

        assertEquals(EntryUploadService.FULL_ASSET_LOCKED, ex.getMessage());
        verifyNoInteractions(r2PresignedUrlService, r2StorageService);
        verify(uploadSessionRepository, never()).save(any());
        verify(assetRepository, never()).save(any());
    }

    @Test
    void h8_finalizeUploadFull_onRejectedOncePublished_is409_deletesObject() {
        Entry e = draftEntry();
        e.setStatus(EntryStatus.REJECTED);
        e.setPublishedAt(java.time.LocalDateTime.now().minusDays(3));
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(e));
        stubSession("upload-id", "private/media/entry-abc/full/uuid-img.jpg",
                "image/jpeg", "img.jpg", "FULL", 1024L);

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> service.finalizeUpload(
                TENANT, USER_ID, new FinalizeUploadRequest(
                        "upload-id", ENTRY_ID, "private/media/entry-abc/full/uuid-img.jpg",
                        "image/jpeg", "img.jpg", 1024L, "FULL", 800, 600, null, null, null, null)));

        assertEquals(EntryUploadService.FULL_ASSET_LOCKED, ex.getMessage());
        verify(r2StorageService).deleteObject("private/media/entry-abc/full/uuid-img.jpg");
        verify(assetRepository, never()).save(any());
    }

    @Test
    void h8_initUploadThumbnail_onRejectedOncePublished_isUnaffected() {
        Entry e = draftEntry();
        e.setStatus(EntryStatus.REJECTED);
        e.setPublishedAt(java.time.LocalDateTime.now().minusDays(3));
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(e));
        when(r2PresignedUrlService.generatePresignedPutUrl(anyString(), eq("image/png"), any()))
                .thenReturn("https://r2.example.com/presigned");

        assertTrue(service.initUpload(TENANT, USER_ID,
                new InitUploadRequest(ENTRY_ID, "thumb.png", "image/png", "THUMBNAIL", 256L)).isPresent());
    }

    @Test
    void h8_initUploadThumbnail_onPublished_isUnaffected() {
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(publishedEntry()));
        when(r2PresignedUrlService.generatePresignedPutUrl(anyString(), eq("image/png"), any()))
                .thenReturn("https://r2.example.com/presigned");

        assertTrue(service.initUpload(TENANT, USER_ID,
                new InitUploadRequest(ENTRY_ID, "thumb.png", "image/png", "THUMBNAIL", 256L)).isPresent());
    }

    @Test
    void h8_finalizeUploadFull_onPublished_is409_deletesObject_andSavesNoAsset() {
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(publishedEntry()));
        stubSession("upload-id", "private/media/entry-abc/full/uuid-img.jpg",
                "image/jpeg", "img.jpg", "FULL", 1024L);

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> service.finalizeUpload(
                TENANT, USER_ID, new FinalizeUploadRequest(
                        "upload-id", ENTRY_ID, "private/media/entry-abc/full/uuid-img.jpg",
                        "image/jpeg", "img.jpg", 1024L, "FULL", 800, 600, null, null, null, null)));

        assertEquals(EntryUploadService.FULL_ASSET_LOCKED, ex.getMessage());
        verify(r2StorageService).deleteObject("private/media/entry-abc/full/uuid-img.jpg");
        verify(assetRepository, never()).save(any());
        verify(entryRepository, never()).save(any());
    }

    // ─── I-03 / EL-SEC-001: creator transition table ───────────

    /** The complete creator table: every pair not listed here is refused. */
    private static final java.util.Set<String> CREATOR_TRANSITIONS = java.util.Set.of(
            "DRAFT>IN_REVIEW",
            "APPROVED>PUBLISHED", "APPROVED>IN_REVIEW",
            "REJECTED>DRAFT", "REJECTED>IN_REVIEW",
            "PUBLISHED>UNLISTED", "PUBLISHED>SUSPENDED", "PUBLISHED>IN_REVIEW",
            "UNLISTED>PUBLISHED", "UNLISTED>SUSPENDED",
            "SUSPENDED>DRAFT",
            "ARCHIVED>DRAFT",
            "DELETED>DRAFT");

    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> allStatusPairs() {
        return java.util.Arrays.stream(EntryStatus.values()).flatMap(from ->
                java.util.Arrays.stream(EntryStatus.values()).map(to -> {
                    boolean allowed = from != to
                            && (to == EntryStatus.ARCHIVED || to == EntryStatus.DELETED
                                || CREATOR_TRANSITIONS.contains(from + ">" + to));
                    return org.junit.jupiter.params.provider.Arguments.of(from, to, allowed);
                }));
    }

    @ParameterizedTest(name = "{0} -> {1} allowed={2}")
    @MethodSource("allStatusPairs")
    void updateStatus_creatorTransitionTable(EntryStatus from, EntryStatus to, boolean allowed) {
        Entry entry = draftEntry();
        entry.setStatus(from);
        entry.setPreviousStatus(EntryStatus.APPROVED);
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(entry));
        when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));

        boolean result = service.updateEntryStatus(
                TENANT, USER_ID, ENTRY_ID, new UpdateEntryStatusRequest(to.name()));

        assertEquals(allowed, result);
        if (allowed) {
            assertEquals(to, entry.getStatus());
        } else {
            assertEquals(from, entry.getStatus());
            // A refused request must not touch the restore target either
            // (ARCHIVED -> ARCHIVED used to overwrite it with ARCHIVED).
            assertEquals(EntryStatus.APPROVED, entry.getPreviousStatus());
            verify(entryRepository, never()).save(any());
        }
    }

    // ─── I-03: edits cannot be used to dodge moderation ────────

    @Test
    void updateMetadata_inReview_moderatedTextChangeIsRefused() {
        Entry entry = draftEntry();
        entry.setStatus(EntryStatus.IN_REVIEW);
        entry.setDescription("Reviewed description");
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(entry));

        for (var edit : java.util.List.of(
                titleEdit("Swapped after submission"),
                new org.earnlumens.mediastore.domain.media.dto.request.UpdateEntryMetadataRequest(
                        null, "Swapped description", null, null, null, null, null, null, null, null, null, null),
                new org.earnlumens.mediastore.domain.media.dto.request.UpdateEntryMetadataRequest(
                        null, null, null, null, null, null, null, "Swapped body", null, null, null, null))) {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> service.updateEntryMetadata(TENANT, USER_ID, ENTRY_ID, edit));
            assertEquals("ENTRY_IN_REVIEW", ex.getMessage());
        }

        assertEquals("My Video", entry.getTitle());
        assertEquals("Reviewed description", entry.getDescription());
        assertNull(entry.getResourceContent());
        verify(entryRepository, never()).save(any());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = EntryStatus.class, names = {"IN_REVIEW", "DELETED"})
    void updateMetadata_inReviewOrDeleted_unchangedTextWithPriceChangeIsStillAccepted(EntryStatus status) {
        Entry entry = draftEntry();
        entry.setStatus(status);
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(entry));
        when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));

        assertTrue(service.updateEntryMetadata(TENANT, USER_ID, ENTRY_ID,
                new org.earnlumens.mediastore.domain.media.dto.request.UpdateEntryMetadataRequest(
                        "My Video", null, false, null, null, null, null, null, null, null, null, null)));

        assertEquals(status, entry.getStatus());
        verify(entryRepository).save(entry);
    }

    @Test
    void updateMetadata_deleted_moderatedTextChangeIsRefused() {
        Entry entry = draftEntry();
        entry.setStatus(EntryStatus.DELETED);
        entry.setPreviousStatus(EntryStatus.PUBLISHED);
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(entry));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.updateEntryMetadata(TENANT, USER_ID, ENTRY_ID, titleEdit("Swapped in the bin")));

        assertEquals("ENTRY_DELETED", ex.getMessage());
        assertEquals("My Video", entry.getTitle());
        verify(entryRepository, never()).save(any());
    }

    @Test
    void initUpload_deleted_isRefused() {
        Entry entry = draftEntry();
        entry.setStatus(EntryStatus.DELETED);
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(entry));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.initUpload(TENANT, USER_ID,
                        new InitUploadRequest(ENTRY_ID, "thumb.png", "image/png", "THUMBNAIL", 256L)));

        assertEquals("ENTRY_DELETED", ex.getMessage());
        verify(uploadSessionRepository, never()).save(any());
    }

    @Test
    void finalizeUpload_deleted_thumbnailIsRefusedAndObjectRemoved() {
        // The session was opened before the entry went to the bin.
        Entry entry = draftEntry();
        entry.setStatus(EntryStatus.DELETED);
        entry.setPreviousStatus(EntryStatus.PUBLISHED);
        entry.setThumbnailR2Key("public/media/entry-abc/thumbnail/approved.jpg");
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(entry));
        stubSession("uid", "public/media/entry-abc/thumbnail/uuid-swap.jpg",
                "image/jpeg", "swap.jpg", "THUMBNAIL", 50_000L);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.finalizeUpload(TENANT, USER_ID, new FinalizeUploadRequest(
                        "uid", ENTRY_ID, "public/media/entry-abc/thumbnail/uuid-swap.jpg",
                        "image/jpeg", "swap.jpg", 50_000L, "THUMBNAIL",
                        800, 450, null, null, null, null)));

        assertEquals("ENTRY_DELETED", ex.getMessage());
        assertEquals("public/media/entry-abc/thumbnail/approved.jpg", entry.getThumbnailR2Key());
        verify(r2StorageService).deleteObject("public/media/entry-abc/thumbnail/uuid-swap.jpg");
        verify(assetRepository, never()).save(any());
        verify(entryRepository, never()).save(any());
    }

    // A review started before the entry went back to DRAFT must not approve
    // whatever the creator turns the draft into afterwards.

    private ModerationJob activeContentJob() {
        ModerationJob job = new ModerationJob();
        job.setId("mod-in-flight");
        job.setTenantId(TENANT);
        job.setEntryId(ENTRY_ID);
        job.setStatus(ModerationJobStatus.PROCESSING);
        when(moderationJobService.findActiveByTenantIdAndEntryId(TENANT, ENTRY_ID))
                .thenReturn(Optional.of(job));
        return job;
    }

    @Test
    void updateStatus_archivedToDraft_cancelsTheReviewInFlight() {
        Entry entry = draftEntry();
        entry.setStatus(EntryStatus.ARCHIVED);
        entry.setPreviousStatus(EntryStatus.IN_REVIEW);
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(entry));
        when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));
        ModerationJob job = activeContentJob();

        assertTrue(service.updateEntryStatus(TENANT, USER_ID, ENTRY_ID, new UpdateEntryStatusRequest("DRAFT")));

        assertEquals(EntryStatus.DRAFT, entry.getStatus());
        verify(moderationJobService).cancelJob(eq(job), anyString());
    }

    @Test
    void unarchiveAndRestore_landingOnDraft_cancelTheReviewInFlight() {
        Entry entry = draftEntry();
        entry.setStatus(EntryStatus.ARCHIVED);
        entry.setPreviousStatus(null);
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(entry));
        when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));
        ModerationJob job = activeContentJob();

        assertTrue(service.unarchiveEntry(TENANT, USER_ID, ENTRY_ID));
        assertEquals(EntryStatus.DRAFT, entry.getStatus());

        entry.setStatus(EntryStatus.DELETED);
        entry.setPreviousStatus(EntryStatus.DRAFT);
        assertTrue(service.restoreDeletedEntry(TENANT, USER_ID, ENTRY_ID));
        assertEquals(EntryStatus.DRAFT, entry.getStatus());

        verify(moderationJobService, times(2)).cancelJob(eq(job), anyString());
    }

    @Test
    void unarchive_backToInReview_keepsTheReviewInFlight() {
        Entry entry = draftEntry();
        entry.setStatus(EntryStatus.ARCHIVED);
        entry.setPreviousStatus(EntryStatus.IN_REVIEW);
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(entry));
        when(entryRepository.save(any(Entry.class))).thenAnswer(inv -> inv.getArgument(0));
        activeContentJob();

        assertTrue(service.unarchiveEntry(TENANT, USER_ID, ENTRY_ID));

        assertEquals(EntryStatus.IN_REVIEW, entry.getStatus());
        verify(moderationJobService, never()).cancelJob(any(), anyString());
    }
}
