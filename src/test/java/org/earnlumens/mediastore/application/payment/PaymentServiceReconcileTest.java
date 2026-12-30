package org.earnlumens.mediastore.application.payment;

import org.earnlumens.mediastore.application.payment.PaymentService.ReconcileOutcome;
import org.earnlumens.mediastore.application.payment.StellarTransactionService.ChainVerdict;
import org.earnlumens.mediastore.domain.media.model.Entitlement;
import org.earnlumens.mediastore.domain.media.model.Order;
import org.earnlumens.mediastore.domain.media.model.OrderStatus;
import org.earnlumens.mediastore.domain.media.model.TargetType;
import org.earnlumens.mediastore.domain.media.repository.EntitlementRepository;
import org.earnlumens.mediastore.domain.media.repository.OrderRepository;
import org.earnlumens.mediastore.infrastructure.config.StellarConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for the payment self-healing logic:
 * <ul>
 *   <li>{@link PaymentService#reconcileOrder(Order)} — Horizon-as-truth recovery
 *       of submitted orders, which are closed as unpaid only on a verdict of the
 *       chain and never for lack of one (PCI-01);</li>
 *   <li>{@code processExistingOrders} — the prepare-time state machine that
 *       reuses, blocks, self-heals or expires previous orders for the same
 *       buyer + target (double-payment guard).</li>
 * </ul>
 */
class PaymentServiceReconcileTest {

    private static final String TENANT = "earnlumens";
    private static final String USER = "user1";
    private static final String ORDER_ID = "order1";
    private static final String TX_HASH = "ffeeddcc00112233ffeeddcc00112233ffeeddcc00112233ffeeddcc00112233";

    private OrderRepository orderRepository;
    private EntitlementRepository entitlementRepository;
    private StellarTransactionService stellarTxService;
    private PaymentService service;

    @BeforeEach
    void setUp() {
        orderRepository = mock(OrderRepository.class);
        entitlementRepository = mock(EntitlementRepository.class);
        when(entitlementRepository.upsertPurchase(any(Entitlement.class)))
                .thenReturn(EntitlementRepository.UpsertOutcome.CREATED);
        stellarTxService = mock(StellarTransactionService.class);
        service = new PaymentService(
                null, null, orderRepository, entitlementRepository,
                stellarTxService, new StellarConfig(), null, null, null, null, null, null);
        when(orderRepository.tryCloseUnpaid(any(), any(), any(), any(), any()))
                .thenReturn(Optional.of(order(OrderStatus.EXPIRED, closedWindow())));
    }

    private Order order(OrderStatus status, LocalDateTime expiresAt) {
        Order o = new Order();
        o.setId(ORDER_ID);
        o.setTenantId(TENANT);
        o.setUserId(USER);
        o.setBuyerWallet("GBUYER");
        o.setAmountXlm(new BigDecimal("10"));
        o.setStellarTxHash(TX_HASH);
        o.setStatus(status);
        o.setExpiresAt(expiresAt);
        o.setTargetType(TargetType.ENTRY);
        o.setEntryId("entry1");
        return o;
    }

    private LocalDateTime openWindow() {
        return LocalDateTime.now(ZoneOffset.UTC).plusSeconds(200);
    }

    private LocalDateTime closedWindow() {
        // Beyond expiresAt + RECONCILE_GRACE_SECONDS — verdict is final.
        return LocalDateTime.now(ZoneOffset.UTC)
                .minusSeconds(PaymentService.RECONCILE_GRACE_SECONDS + 60);
    }

    // ── reconcileOrder ───────────────────────────────────────────

    @Test
    void reconcile_rejectsNonReconcilableStatus() {
        assertThrows(IllegalArgumentException.class,
                () -> service.reconcileOrder(order(OrderStatus.PENDING, openWindow())));
        assertThrows(IllegalArgumentException.class,
                () -> service.reconcileOrder(order(OrderStatus.COMPLETED, openWindow())));
    }

    @Test
    void reconcile_confirmedOnChain_completesAndCreatesEntitlement() {
        Order stuck = order(OrderStatus.PROCESSING, closedWindow());
        when(stellarTxService.verifyTransactionOnChain(eq(TX_HASH), any(Order.class))).thenReturn(ChainVerdict.CONFIRMED);
        when(orderRepository.existsCompletedByStellarTxHashExcludingOrder(TX_HASH, ORDER_ID)).thenReturn(false);
        when(orderRepository.tryCompleteFrom(eq(TENANT), eq(ORDER_ID), eq(OrderStatus.PROCESSING),
                eq(TX_HASH), any()))
                .thenReturn(Optional.of(order(OrderStatus.COMPLETED, closedWindow())));

        ReconcileOutcome outcome = service.reconcileOrder(stuck);

        assertEquals(ReconcileOutcome.COMPLETED, outcome);
        verify(entitlementRepository).upsertPurchase(any(Entitlement.class));
        verify(orderRepository).expirePendingOrdersForUserExcept(TENANT, USER, ORDER_ID);
    }

    @Test
    void reconcile_prematureFailed_landedLater_isPromotedToCompleted() {
        Order failed = order(OrderStatus.FAILED, openWindow());
        when(stellarTxService.verifyTransactionOnChain(eq(TX_HASH), any(Order.class))).thenReturn(ChainVerdict.CONFIRMED);
        when(orderRepository.existsCompletedByStellarTxHashExcludingOrder(TX_HASH, ORDER_ID)).thenReturn(false);
        when(orderRepository.tryCompleteFrom(eq(TENANT), eq(ORDER_ID), eq(OrderStatus.FAILED),
                eq(TX_HASH), any()))
                .thenReturn(Optional.of(order(OrderStatus.COMPLETED, openWindow())));

        assertEquals(ReconcileOutcome.COMPLETED, service.reconcileOrder(failed));
        verify(entitlementRepository).upsertPurchase(any(Entitlement.class));
    }

    @Test
    void reconcile_confirmedButReplayed_finalizesAsExpired() {
        Order stuck = order(OrderStatus.PROCESSING, closedWindow());
        when(stellarTxService.verifyTransactionOnChain(eq(TX_HASH), any(Order.class))).thenReturn(ChainVerdict.CONFIRMED);
        when(orderRepository.existsCompletedByStellarTxHashExcludingOrder(TX_HASH, ORDER_ID)).thenReturn(true);

        ReconcileOutcome outcome = service.reconcileOrder(stuck);

        assertEquals(ReconcileOutcome.FINALIZED_NOT_ON_CHAIN, outcome);
        verify(orderRepository).tryCloseUnpaid(eq(TENANT), eq(ORDER_ID), eq(OrderStatus.PROCESSING), any(), isNull());
        verify(entitlementRepository, never()).upsertPurchase(any());
    }

    @Test
    void reconcile_casLost_orderNowCompleted_ensuresEntitlement() {
        Order stuck = order(OrderStatus.PROCESSING, closedWindow());
        when(stellarTxService.verifyTransactionOnChain(eq(TX_HASH), any(Order.class))).thenReturn(ChainVerdict.CONFIRMED);
        when(orderRepository.existsCompletedByStellarTxHashExcludingOrder(TX_HASH, ORDER_ID)).thenReturn(false);
        when(orderRepository.tryCompleteFrom(any(), any(), any(), any(), any())).thenReturn(Optional.empty());
        when(orderRepository.findByTenantIdAndId(TENANT, ORDER_ID))
                .thenReturn(Optional.of(order(OrderStatus.COMPLETED, closedWindow())));

        assertEquals(ReconcileOutcome.COMPLETED, service.reconcileOrder(stuck));
        verify(entitlementRepository).upsertPurchase(any(Entitlement.class));
    }

    @Test
    void reconcile_casLost_orderNotCompleted_staysInFlight() {
        Order stuck = order(OrderStatus.PROCESSING, closedWindow());
        when(stellarTxService.verifyTransactionOnChain(eq(TX_HASH), any(Order.class))).thenReturn(ChainVerdict.CONFIRMED);
        when(orderRepository.existsCompletedByStellarTxHashExcludingOrder(TX_HASH, ORDER_ID)).thenReturn(false);
        when(orderRepository.tryCompleteFrom(any(), any(), any(), any(), any())).thenReturn(Optional.empty());
        when(orderRepository.findByTenantIdAndId(TENANT, ORDER_ID))
                .thenReturn(Optional.of(order(OrderStatus.PROCESSING, closedWindow())));

        assertEquals(ReconcileOutcome.IN_FLIGHT, service.reconcileOrder(stuck));
        verify(entitlementRepository, never()).upsertPurchase(any());
    }

    @Test
    void reconcile_notOnChain_windowStillOpen_noVerdict() {
        Order stuck = order(OrderStatus.PROCESSING, openWindow());
        when(stellarTxService.verifyTransactionOnChain(eq(TX_HASH), any(Order.class))).thenReturn(ChainVerdict.UNDETERMINED);

        assertEquals(ReconcileOutcome.IN_FLIGHT, service.reconcileOrder(stuck));
        verify(orderRepository, never()).tryTransitionStatus(any(), any(), any(), any());
        verify(entitlementRepository, never()).upsertPurchase(any());
    }

    @ParameterizedTest
    @CsvSource({"FAILED_ON_CHAIN,FINALIZED_NOT_ON_CHAIN", "NEVER_LANDED,FINALIZED_NOT_ON_CHAIN",
            "NEVER_LANDED_NOT_UNANIMOUS,CLOSED_NOT_UNANIMOUSLY"})
    void reconcile_provenUnpaid_closesWithTheVerdict(ChainVerdict verdict, ReconcileOutcome expected) {
        Order stuck = order(OrderStatus.PROCESSING, closedWindow());
        when(stellarTxService.verifyTransactionOnChain(eq(TX_HASH), any(Order.class))).thenReturn(verdict);

        assertEquals(expected, service.reconcileOrder(stuck));
        // A failed tx is in the ledger: final. An absence is looked at again.
        verify(orderRepository).tryCloseUnpaid(eq(TENANT), eq(ORDER_ID), eq(OrderStatus.PROCESSING), any(),
                verdict == ChainVerdict.FAILED_ON_CHAIN ? isNull() : notNull());
        verify(entitlementRepository, never()).upsertPurchase(any());
    }

    @ParameterizedTest
    @CsvSource({"NEVER_LANDED,COMPLETED,COMPLETED", "NEVER_LANDED,EXPIRED,FINALIZED_NOT_ON_CHAIN",
            "NEVER_LANDED,PROCESSING,IN_FLIGHT", "NEVER_LANDED,FAILED,IN_FLIGHT",
            "NEVER_LANDED_NOT_UNANIMOUS,COMPLETED,COMPLETED", "NEVER_LANDED_NOT_UNANIMOUS,EXPIRED,CLOSED_NOT_UNANIMOUSLY"})
    void reconcile_closingLostToAnotherThread_answersWhatThatThreadLeft(ChainVerdict verdict, OrderStatus left,
                                                                        ReconcileOutcome expected) {
        when(stellarTxService.verifyTransactionOnChain(eq(TX_HASH), any(Order.class))).thenReturn(verdict);
        when(orderRepository.tryCloseUnpaid(any(), any(), any(), any(), any())).thenReturn(Optional.empty());
        when(orderRepository.findByTenantIdAndId(TENANT, ORDER_ID))
                .thenReturn(Optional.of(order(left, closedWindow())));

        assertEquals(expected, service.reconcileOrder(order(OrderStatus.PROCESSING, closedWindow())));
    }

    /** PCI-01: whatever the time elapsed, not knowing never closes an order nor releases content. */
    @ParameterizedTest
    @CsvSource({"PROCESSING,UNDETERMINED,IN_FLIGHT", "PROCESSING,UNREADABLE,UNREADABLE",
            "FAILED,UNDETERMINED,IN_FLIGHT", "FAILED,UNREADABLE,UNREADABLE",
            "EXPIRED,UNDETERMINED,IN_FLIGHT", "EXPIRED,UNREADABLE,UNREADABLE"})
    void reconcile_withoutAVerdict_leavesTheOrderUntouched(OrderStatus status, ChainVerdict verdict,
                                                           ReconcileOutcome expected) {
        for (LocalDateTime expiresAt : Arrays.asList(openWindow(), closedWindow(),
                LocalDateTime.now(ZoneOffset.UTC).minusDays(30), null)) {
            Order unsettled = order(status, expiresAt);
            unsettled.setSignedXdr("signed");
            when(stellarTxService.verifyTransactionOnChain(eq(TX_HASH), any(Order.class))).thenReturn(verdict);

            assertEquals(expected, service.reconcileOrder(unsettled));
        }
        verifyNoInteractions(orderRepository, entitlementRepository);
    }

    @Test
    void reconcile_expiredWithoutVerdict_butPaid_isCompleted() {
        Order lost = order(OrderStatus.EXPIRED, closedWindow());
        lost.setSignedXdr("signed");
        when(stellarTxService.verifyTransactionOnChain(eq(TX_HASH), any(Order.class)))
                .thenReturn(ChainVerdict.CONFIRMED);
        when(orderRepository.tryCompleteFrom(eq(TENANT), eq(ORDER_ID), eq(OrderStatus.EXPIRED), eq(TX_HASH), any()))
                .thenReturn(Optional.of(order(OrderStatus.COMPLETED, closedWindow())));

        assertEquals(ReconcileOutcome.COMPLETED, service.reconcileOrder(lost));
        verify(entitlementRepository).upsertPurchase(any(Entitlement.class));
    }

    @Test
    void reconcile_expiredForGoodOrNeverSubmitted_isRejected() {
        Order settled = order(OrderStatus.EXPIRED, closedWindow());
        settled.setSignedXdr("signed");
        settled.setChainVerdictAt(LocalDateTime.now(ZoneOffset.UTC));

        assertThrows(IllegalArgumentException.class, () -> service.reconcileOrder(settled));
        assertThrows(IllegalArgumentException.class,
                () -> service.reconcileOrder(order(OrderStatus.EXPIRED, closedWindow())));
        verifyNoInteractions(stellarTxService);
    }

    // ── processExistingOrders (prepare-time state machine) ───────

    /** Reusable order, or null; {@link #unsettled} keeps the orders a new transaction must exclude. */
    private Order invokeProcess(Order existing) {
        Object result = ReflectionTestUtils.invokeMethod(service, "processExistingOrders", List.of(existing));
        unsettled = ReflectionTestUtils.invokeMethod(result, "unsettled");
        return ReflectionTestUtils.invokeMethod(result, "reusable");
    }

    private List<Order> unsettled;

    @Test
    void existing_completedWithEntitlement_rejectsAsAlreadyPurchased() {
        Order completed = order(OrderStatus.COMPLETED, closedWindow());
        when(entitlementRepository.findOrderIdsWithEntitlements(List.of(ORDER_ID)))
                .thenReturn(Set.of(ORDER_ID));

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> invokeProcess(completed));
        assertEquals("Content already purchased", e.getMessage());
        verify(entitlementRepository, never()).upsertPurchase(any());
    }

    @Test
    void existing_completedWithoutEntitlement_selfHealsThenRejects() {
        Order completed = order(OrderStatus.COMPLETED, closedWindow());
        when(entitlementRepository.findOrderIdsWithEntitlements(List.of(ORDER_ID)))
                .thenReturn(Set.of());

        assertThrows(IllegalStateException.class, () -> invokeProcess(completed));
        verify(entitlementRepository).upsertPurchase(any(Entitlement.class));
    }

    @Test
    void existing_freshPending_isReused() {
        Order pending = order(OrderStatus.PENDING, openWindow());

        assertSame(pending, invokeProcess(pending));
        verify(orderRepository, never()).tryTransitionStatus(any(), any(), any(), any());
    }

    @Test
    void existing_stalePending_isExpired() {
        Order stale = order(OrderStatus.PENDING, LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1));

        assertNull(invokeProcess(stale));
        verify(orderRepository).tryTransitionStatus(TENANT, ORDER_ID, OrderStatus.PENDING, OrderStatus.EXPIRED);
    }

    @Test
    void existing_processingInFlight_blocksWithPaymentInProgress() {
        // Not on-chain yet but the tx window is open: a submit may still be
        // running — creating a new order here is the double-payment path.
        Order processing = order(OrderStatus.PROCESSING, openWindow());
        when(stellarTxService.verifyTransactionOnChain(eq(TX_HASH), any(Order.class))).thenReturn(ChainVerdict.UNDETERMINED);

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> invokeProcess(processing));
        assertEquals("PAYMENT_IN_PROGRESS", e.getMessage());
    }

    @Test
    void existing_processingConfirmedOnChain_rejectsAsAlreadyPurchased() {
        Order processing = order(OrderStatus.PROCESSING, openWindow());
        when(stellarTxService.verifyTransactionOnChain(eq(TX_HASH), any(Order.class))).thenReturn(ChainVerdict.CONFIRMED);
        when(orderRepository.existsCompletedByStellarTxHashExcludingOrder(TX_HASH, ORDER_ID)).thenReturn(false);
        when(orderRepository.tryCompleteFrom(eq(TENANT), eq(ORDER_ID), eq(OrderStatus.PROCESSING),
                eq(TX_HASH), any()))
                .thenReturn(Optional.of(order(OrderStatus.COMPLETED, openWindow())));

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> invokeProcess(processing));
        assertEquals("Content already purchased", e.getMessage());
        verify(entitlementRepository).upsertPurchase(any(Entitlement.class));
    }

    @Test
    void existing_processingProvenUnpaid_allowsNewPurchase() {
        Order processing = order(OrderStatus.PROCESSING, closedWindow());
        when(stellarTxService.verifyTransactionOnChain(eq(TX_HASH), any(Order.class)))
                .thenReturn(ChainVerdict.NEVER_LANDED);

        assertNull(invokeProcess(processing));
        assertTrue(unsettled.isEmpty());
        verify(orderRepository).tryCloseUnpaid(eq(TENANT), eq(ORDER_ID), eq(OrderStatus.PROCESSING), any(), notNull());
    }

    @ParameterizedTest
    @EnumSource(value = ChainVerdict.class, names = {"UNDETERMINED", "UNREADABLE"})
    void existing_processingWindowClosedWithoutVerdict_keepsBlocking(ChainVerdict verdict) {
        Order processing = order(OrderStatus.PROCESSING, closedWindow());
        when(stellarTxService.verifyTransactionOnChain(eq(TX_HASH), any(Order.class))).thenReturn(verdict);

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> invokeProcess(processing));
        assertEquals("PAYMENT_IN_PROGRESS", e.getMessage());
        verifyNoInteractions(orderRepository);
    }

    /** PCI-02: a retry never closes the earlier order; it only gets through if it excludes its payment. */
    @ParameterizedTest
    @EnumSource(value = ChainVerdict.class, names = {"UNDETERMINED", "UNREADABLE"})
    void existing_failedWithoutVerdict_isKeptAndMustBeExcluded(ChainVerdict verdict) {
        Order failed = order(OrderStatus.FAILED, openWindow());
        when(stellarTxService.verifyTransactionOnChain(eq(TX_HASH), any(Order.class))).thenReturn(verdict);

        assertNull(invokeProcess(failed));
        assertEquals(List.of(failed), unsettled);
        verifyNoInteractions(orderRepository);
    }

    @Test
    void existing_failedProvenUnpaid_isRetriedFreely() {
        Order failed = order(OrderStatus.FAILED, openWindow());
        when(stellarTxService.verifyTransactionOnChain(eq(TX_HASH), any(Order.class)))
                .thenReturn(ChainVerdict.FAILED_ON_CHAIN);

        assertNull(invokeProcess(failed));
        assertTrue(unsettled.isEmpty());
        verify(orderRepository).tryCloseUnpaid(eq(TENANT), eq(ORDER_ID), eq(OrderStatus.FAILED), any(), isNull());
    }

    @Test
    void existing_failedButLandedOnChain_rejectsAsAlreadyPurchased() {
        Order failed = order(OrderStatus.FAILED, openWindow());
        when(stellarTxService.verifyTransactionOnChain(eq(TX_HASH), any(Order.class))).thenReturn(ChainVerdict.CONFIRMED);
        when(orderRepository.existsCompletedByStellarTxHashExcludingOrder(TX_HASH, ORDER_ID)).thenReturn(false);
        when(orderRepository.tryCompleteFrom(eq(TENANT), eq(ORDER_ID), eq(OrderStatus.FAILED),
                eq(TX_HASH), any()))
                .thenReturn(Optional.of(order(OrderStatus.COMPLETED, openWindow())));

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> invokeProcess(failed));
        assertEquals("Content already purchased", e.getMessage());
        verify(entitlementRepository).upsertPurchase(any(Entitlement.class));
    }

    @Test
    void anAbsence_isLookedAtAgainTwice_countingFromTheFirstProof() {
        LocalDateTime provenAt = LocalDateTime.of(2026, 12, 1, 10, 0);
        LocalDateTime inAnHour = provenAt.plusHours(1);
        LocalDateTime inADay = provenAt.plusDays(1);
        ChainVerdict absent = ChainVerdict.NEVER_LANDED;

        assertEquals(inAnHour, PaymentService.nextAbsenceCheck(absent, provenAt, provenAt));
        // The buyer came back meanwhile: that look does not replace the scheduled one.
        assertEquals(inAnHour, PaymentService.nextAbsenceCheck(absent, provenAt, provenAt.plusMinutes(59)));
        assertEquals(inADay, PaymentService.nextAbsenceCheck(absent, provenAt, inAnHour));
        assertNull(PaymentService.nextAbsenceCheck(absent, provenAt, inADay));
        assertNull(PaymentService.nextAbsenceCheck(ChainVerdict.FAILED_ON_CHAIN, provenAt, provenAt));

        // Until the last look, a new payment has to exclude an order that not every node says was unpaid.
        ChainVerdict notUnanimous = ChainVerdict.NEVER_LANDED_NOT_UNANIMOUS;
        assertEquals(inAnHour, PaymentService.nextAbsenceCheck(notUnanimous, provenAt, provenAt));
        assertEquals(ReconcileOutcome.CLOSED_NOT_UNANIMOUSLY, PaymentService.closingOutcome(notUnanimous, inADay));
        assertEquals(ReconcileOutcome.FINALIZED_NOT_ON_CHAIN, PaymentService.closingOutcome(notUnanimous, null));
        assertEquals(ReconcileOutcome.FINALIZED_NOT_ON_CHAIN, PaymentService.closingOutcome(absent, inADay));
    }

    @Test
    void existing_expiredOrderNeverSubmittedOrSettled_isIgnored() {
        Order settled = order(OrderStatus.EXPIRED, closedWindow());
        settled.setSignedXdr("signed");
        settled.setChainVerdictAt(LocalDateTime.now(ZoneOffset.UTC));

        assertNull(invokeProcess(settled));
        assertNull(invokeProcess(order(OrderStatus.EXPIRED, closedWindow())));
        verifyNoInteractions(stellarTxService);
    }

    @Test
    void existing_expiredWithoutVerdict_isCheckedBeforeSellingAgain() {
        Order lost = order(OrderStatus.EXPIRED, closedWindow());
        lost.setSignedXdr("signed");
        when(stellarTxService.verifyTransactionOnChain(eq(TX_HASH), any(Order.class)))
                .thenReturn(ChainVerdict.UNREADABLE);

        assertNull(invokeProcess(lost));
        assertEquals(List.of(lost), unsettled);
    }
}
