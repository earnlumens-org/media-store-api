package org.earnlumens.mediastore.application.media;

import org.earnlumens.mediastore.application.media.MediaEntitlementService.RemoteCheck;
import org.earnlumens.mediastore.domain.media.model.*;
import org.earnlumens.mediastore.domain.media.repository.AssetRepository;
import org.earnlumens.mediastore.domain.media.repository.CollectionRepository;
import org.earnlumens.mediastore.domain.media.repository.EntitlementRepository;
import org.earnlumens.mediastore.domain.media.repository.EntryRepository;
import org.earnlumens.mediastore.domain.media.repository.OrderRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Who may send an entry to a remote receiver (Chromecast, AirPlay), through
 * the real {@link ContentAccessPolicy}: video and audio only; published and
 * open to the viewer, or purchased and archived afterwards. Web playback
 * ({@link MediaEntitlementService#check}) must not change.
 */
class RemotePlaybackEntitlementTest {

    private static final String TENANT = "earnlumens";
    private static final String OWNER_ID = "owner-user-001";
    private static final String BUYER_ID = "buyer-user-002";
    private static final String STRANGER_ID = "stranger-003";
    private static final String ENTRY_ID = "entry-abc";
    private static final String ORDER_ID = "order-001";

    private EntryRepository entryRepository;
    private EntitlementRepository entitlementRepository;
    private AssetRepository assetRepository;
    private OrderRepository orderRepository;
    private MediaEntitlementService service;

    @BeforeEach
    void setUp() {
        entryRepository = mock(EntryRepository.class);
        entitlementRepository = mock(EntitlementRepository.class);
        assetRepository = mock(AssetRepository.class);
        orderRepository = mock(OrderRepository.class);
        service = new MediaEntitlementService(
                entryRepository, assetRepository,
                new ContentAccessPolicy(entitlementRepository, mock(CollectionRepository.class), orderRepository));

        Asset asset = new Asset();
        asset.setId("asset-001");
        asset.setTenantId(TENANT);
        asset.setEntryId(ENTRY_ID);
        asset.setR2Key("private/media/entry-abc/video.mp4");
        asset.setContentType("video/mp4");
        asset.setFileName("video.mp4");
        asset.setKind(MediaKind.FULL);
        asset.setStatus(AssetStatus.READY);
        when(assetRepository.findByTenantIdAndEntryIdAndKindAndStatus(
                TENANT, ENTRY_ID, MediaKind.FULL, AssetStatus.READY))
                .thenReturn(Optional.of(asset));
    }

    private Entry entry(EntryType type, EntryStatus status, boolean paid) {
        Entry e = new Entry();
        e.setId(ENTRY_ID);
        e.setTenantId(TENANT);
        e.setUserId(OWNER_ID);
        e.setType(type);
        e.setStatus(status);
        e.setPaid(paid);
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.of(e));
        return e;
    }

    private Entry archived(EntryStatus archivedFrom) {
        Entry e = entry(EntryType.VIDEO, EntryStatus.ARCHIVED, true);
        e.setPreviousStatus(archivedFrom);
        return e;
    }

    /** An ACTIVE PURCHASE entitlement of the buyer, backed by an order in {@code orderStatus}. */
    private void purchase(OrderStatus orderStatus) {
        Entitlement ent = new Entitlement();
        ent.setId("ent-001");
        ent.setTenantId(TENANT);
        ent.setUserId(BUYER_ID);
        ent.setEntryId(ENTRY_ID);
        ent.setTargetType(TargetType.ENTRY);
        ent.setGrantType(GrantType.PURCHASE);
        ent.setOrderId(ORDER_ID);
        ent.setStatus(EntitlementStatus.ACTIVE);
        ent.setGrantedAt(LocalDateTime.of(2026, 6, 1, 12, 0));

        Order order = new Order();
        order.setId(ORDER_ID);
        order.setTenantId(TENANT);
        order.setUserId(BUYER_ID);
        order.setStatus(orderStatus);
        order.setStellarTxHash(orderStatus == OrderStatus.COMPLETED ? "abc123txhash" : null);

        when(entitlementRepository.findByTenantIdAndUserIdAndEntryIdAndStatus(
                TENANT, BUYER_ID, ENTRY_ID, EntitlementStatus.ACTIVE))
                .thenReturn(Optional.of(ent));
        when(orderRepository.findByTenantIdAndId(TENANT, ORDER_ID)).thenReturn(Optional.of(order));
    }

    private void purchase() {
        purchase(OrderStatus.COMPLETED);
    }

    /** What a revocation leaves behind: no ACTIVE entitlement for the buyer. */
    private void revokePurchase() {
        when(entitlementRepository.findByTenantIdAndUserIdAndEntryIdAndStatus(
                TENANT, BUYER_ID, ENTRY_ID, EntitlementStatus.ACTIVE))
                .thenReturn(Optional.empty());
    }

    private RemoteCheck remote(String userId) {
        return service.checkRemotePlayback(TENANT, userId, ENTRY_ID);
    }

    private static void assertGranted(RemoteCheck check, StreamAccessBasis basis) {
        assertTrue(check.granted(), "a token must be granted");
        assertEquals(basis, check.basis().orElseThrow());
        assertEquals("private/media/entry-abc/video.mp4", check.response().orElseThrow().r2Key());
    }

    /** Refused for remote playback while web access stands. */
    private static void assertWebOnly(RemoteCheck check) {
        assertFalse(check.granted(), "no token may be granted");
        assertEquals(AccessDecision.ALLOWED, check.decision());
        assertTrue(check.basis().isEmpty());
        assertTrue(check.response().isEmpty());
    }

    private static void assertDenied(RemoteCheck check, AccessDecision decision) {
        assertFalse(check.granted(), "no token may be granted");
        assertEquals(decision, check.decision());
    }

    // ─── Case (i): published, and the viewer may open it ─────────

    @Test
    void freePublishedVideo_anonymous_isGrantedAsPublic() {
        entry(EntryType.VIDEO, EntryStatus.PUBLISHED, false);
        assertGranted(remote(null), StreamAccessBasis.PUBLIC);
    }

    @Test
    void freePublishedAudio_signedInVisitor_isGrantedAsPublic() {
        entry(EntryType.AUDIO, EntryStatus.PUBLISHED, false);
        assertGranted(remote(STRANGER_ID), StreamAccessBasis.PUBLIC);
    }

    @ParameterizedTest
    @EnumSource(value = EntryStatus.class, names = {"PUBLISHED", "UNLISTED"})
    void paidPublished_buyer_isGrantedAsEntitlement(EntryStatus status) {
        entry(EntryType.VIDEO, status, true);
        purchase();
        assertGranted(remote(BUYER_ID), StreamAccessBasis.ENTITLEMENT);
    }

    @Test
    void paidPublished_author_isGrantedAsOwner() {
        entry(EntryType.VIDEO, EntryStatus.PUBLISHED, true);
        assertGranted(remote(OWNER_ID), StreamAccessBasis.OWNER);
    }

    @Test
    void paidPublished_withoutPurchase_isDeniedLocked() {
        entry(EntryType.VIDEO, EntryStatus.PUBLISHED, true);
        assertDenied(remote(null), AccessDecision.DENIED_LOCKED);
        assertDenied(remote(STRANGER_ID), AccessDecision.DENIED_LOCKED);
    }

    @Test
    void paidPublished_purchaseNotConfirmedOnChain_isDeniedLocked() {
        entry(EntryType.VIDEO, EntryStatus.PUBLISHED, true);
        purchase(OrderStatus.PENDING);
        assertDenied(remote(BUYER_ID), AccessDecision.DENIED_LOCKED);
    }

    // ─── Never for content that is not published, the author included ───

    @ParameterizedTest
    @EnumSource(value = EntryStatus.class,
            names = {"DRAFT", "IN_REVIEW", "APPROVED", "REJECTED", "SUSPENDED", "ARCHIVED", "DELETED"})
    void notPublished_author_getsNoToken_andKeepsWebAccess(EntryStatus status) {
        Entry e = entry(EntryType.VIDEO, status, true);
        e.setPreviousStatus(EntryStatus.PUBLISHED);

        assertWebOnly(remote(OWNER_ID));
        assertEquals(AccessDecision.ALLOWED, service.check(TENANT, OWNER_ID, ENTRY_ID).decision());
    }

    @ParameterizedTest
    @EnumSource(value = EntryStatus.class,
            names = {"DRAFT", "IN_REVIEW", "APPROVED", "REJECTED", "SUSPENDED", "DELETED"})
    void notPublishedAndNotArchived_buyer_getsNoToken_andKeepsWebAccess(EntryStatus status) {
        Entry e = entry(EntryType.VIDEO, status, true);
        e.setPreviousStatus(EntryStatus.PUBLISHED);
        purchase();

        assertWebOnly(remote(BUYER_ID));
        assertEquals(AccessDecision.ALLOWED, service.check(TENANT, BUYER_ID, ENTRY_ID).decision());
    }

    @ParameterizedTest
    @EnumSource(value = EntryStatus.class,
            names = {"DRAFT", "IN_REVIEW", "APPROVED", "REJECTED", "SUSPENDED", "ARCHIVED", "DELETED"})
    void notPublished_free_visitorIsDeniedHidden(EntryStatus status) {
        entry(EntryType.VIDEO, status, false).setPreviousStatus(EntryStatus.PUBLISHED);
        assertDenied(remote(null), AccessDecision.DENIED_HIDDEN);
        assertDenied(remote(STRANGER_ID), AccessDecision.DENIED_HIDDEN);
    }

    // ─── Video and audio only ────────────────────────────────────

    @ParameterizedTest
    @EnumSource(value = EntryType.class, names = {"IMAGE", "RESOURCE", "COLLECTION"})
    void otherTypes_getNoToken_whoeverAsks(EntryType type) {
        entry(type, EntryStatus.PUBLISHED, true);
        purchase();
        assertWebOnly(remote(OWNER_ID));
        assertWebOnly(remote(BUYER_ID));

        entry(type, EntryStatus.PUBLISHED, false);
        assertWebOnly(remote(null));

        Entry archivedResource = entry(type, EntryStatus.ARCHIVED, true);
        archivedResource.setPreviousStatus(EntryStatus.PUBLISHED);
        assertWebOnly(remote(BUYER_ID));
    }

    // ─── Case (ii): purchased, archived afterwards ───────────────

    @ParameterizedTest
    @EnumSource(value = EntryStatus.class, names = {"PUBLISHED", "UNLISTED"})
    void purchasedThenArchived_buyer_isGrantedAsArchivedPurchase(EntryStatus archivedFrom) {
        archived(archivedFrom);
        purchase();
        assertGranted(remote(BUYER_ID), StreamAccessBasis.ARCHIVED_PURCHASE);
    }

    @Test
    void purchasedThenArchived_underModerationBlock_isDeniedBlocked_forEveryone() {
        Entry e = archived(EntryStatus.PUBLISHED);
        e.setModerationBlock(new ModerationBlock("case-1", "legal takedown", "EarnLumens", LocalDateTime.now()));
        purchase();

        assertDenied(remote(BUYER_ID), AccessDecision.DENIED_BLOCKED);
        assertDenied(remote(OWNER_ID), AccessDecision.DENIED_BLOCKED);
    }

    @Test
    void purchasedThenArchived_entitlementRevoked_isDenied() {
        archived(EntryStatus.PUBLISHED);
        purchase();
        revokePurchase();
        assertDenied(remote(BUYER_ID), AccessDecision.DENIED_HIDDEN);
    }

    @Test
    void purchasedThenArchived_orderNotCompleted_isDenied() {
        archived(EntryStatus.PUBLISHED);
        purchase(OrderStatus.FAILED);
        assertDenied(remote(BUYER_ID), AccessDecision.DENIED_HIDDEN);
    }

    @Test
    void archived_viewerWhoDidNotBuy_isDenied() {
        archived(EntryStatus.PUBLISHED);
        purchase();
        assertDenied(remote(STRANGER_ID), AccessDecision.DENIED_HIDDEN);
        assertDenied(remote(null), AccessDecision.DENIED_HIDDEN);
    }

    @Test
    void archived_author_getsNoToken() {
        archived(EntryStatus.PUBLISHED);
        assertWebOnly(remote(OWNER_ID));
    }

    @ParameterizedTest
    @EnumSource(value = EntryStatus.class,
            names = {"DRAFT", "IN_REVIEW", "APPROVED", "REJECTED", "SUSPENDED", "ARCHIVED", "DELETED"})
    void archivedFromAStatusThatWasNotPublished_buyer_getsNoToken(EntryStatus archivedFrom) {
        archived(archivedFrom);
        purchase();
        assertWebOnly(remote(BUYER_ID));
    }

    @Test
    void archivedWithNoRecordOfThePreviousStatus_buyer_getsNoToken() {
        archived(null);
        purchase();
        assertWebOnly(remote(BUYER_ID));
    }

    // ─── Renewal: every request is evaluated again ───────────────

    @Test
    void renewal_followsTheEntry_andIsRefusedOnceItsCaseNoLongerHolds() {
        Entry e = entry(EntryType.VIDEO, EntryStatus.PUBLISHED, true);
        purchase();
        assertGranted(remote(BUYER_ID), StreamAccessBasis.ENTITLEMENT);

        // The author archives it: the buyer renews under the other case.
        e.setPreviousStatus(EntryStatus.PUBLISHED);
        e.setStatus(EntryStatus.ARCHIVED);
        assertGranted(remote(BUYER_ID), StreamAccessBasis.ARCHIVED_PURCHASE);

        // It is sent back to review: no case holds.
        e.setStatus(EntryStatus.IN_REVIEW);
        assertWebOnly(remote(BUYER_ID));

        // Published again, then the purchase is revoked.
        e.setStatus(EntryStatus.PUBLISHED);
        assertGranted(remote(BUYER_ID), StreamAccessBasis.ENTITLEMENT);
        revokePurchase();
        assertDenied(remote(BUYER_ID), AccessDecision.DENIED_LOCKED);
    }

    @Test
    void renewal_isRefusedOnceTheEntryIsBlocked() {
        Entry e = entry(EntryType.VIDEO, EntryStatus.PUBLISHED, false);
        assertGranted(remote(null), StreamAccessBasis.PUBLIC);

        e.setModerationBlock(new ModerationBlock("case-2", "takedown", "EarnLumens", LocalDateTime.now()));
        assertDenied(remote(null), AccessDecision.DENIED_BLOCKED);
    }

    // ─── Edges ───────────────────────────────────────────────────

    @Test
    void unknownEntry_isDeniedHidden() {
        when(entryRepository.findByTenantIdAndId(TENANT, ENTRY_ID)).thenReturn(Optional.empty());
        assertDenied(remote(BUYER_ID), AccessDecision.DENIED_HIDDEN);
    }

    @Test
    void publishedWithoutAReadyAsset_isDenied() {
        entry(EntryType.VIDEO, EntryStatus.PUBLISHED, false);
        when(assetRepository.findByTenantIdAndEntryIdAndKindAndStatus(
                TENANT, ENTRY_ID, MediaKind.FULL, AssetStatus.READY))
                .thenReturn(Optional.empty());
        assertDenied(remote(null), AccessDecision.DENIED_HIDDEN);
    }
}
