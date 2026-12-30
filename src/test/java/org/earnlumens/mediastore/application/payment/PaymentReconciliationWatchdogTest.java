package org.earnlumens.mediastore.application.payment;

import org.earnlumens.mediastore.application.plan.PlanOrderService;
import org.earnlumens.mediastore.domain.media.model.Order;
import org.earnlumens.mediastore.domain.media.model.OrderStatus;
import org.earnlumens.mediastore.domain.media.model.TargetType;
import org.earnlumens.mediastore.domain.media.repository.EntitlementRepository;
import org.earnlumens.mediastore.domain.media.repository.OrderRepository;
import org.earnlumens.mediastore.infrastructure.lock.DistributedLockService;
import org.earnlumens.mediastore.infrastructure.persistence.plan.PlanOrderDocument;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link PaymentReconciliationWatchdog}: scan delegation,
 * distributed-lock gating, missing-entitlement repair and error isolation.
 */
class PaymentReconciliationWatchdogTest {

    private OrderRepository orderRepository;
    private EntitlementRepository entitlementRepository;
    private PaymentService paymentService;
    private PlanOrderService planOrderService;
    private DistributedLockService lockService;
    private PaymentReconciliationWatchdog watchdog;

    @BeforeEach
    void setUp() {
        orderRepository = mock(OrderRepository.class);
        entitlementRepository = mock(EntitlementRepository.class);
        paymentService = mock(PaymentService.class);
        planOrderService = mock(PlanOrderService.class);
        lockService = mock(DistributedLockService.class);
        when(lockService.tryAcquire(anyString(), any())).thenReturn(true);
        watchdog = new PaymentReconciliationWatchdog(
                orderRepository, entitlementRepository, paymentService, planOrderService, lockService, true, 24);
    }

    private Order order(String id, OrderStatus status) {
        Order o = new Order();
        o.setId(id);
        o.setTenantId("earnlumens");
        o.setUserId("user1");
        o.setStatus(status);
        o.setStellarTxHash("hash-" + id);
        return o;
    }

    @Test
    void run_lockNotAcquired_doesNothing() {
        when(lockService.tryAcquire(anyString(), any())).thenReturn(false);

        watchdog.run();

        verifyNoInteractions(orderRepository, entitlementRepository, paymentService, planOrderService);
    }

    @Test
    void run_reconcilesStuckProcessingAndFailedOrders() {
        Order stuck = order("o1", OrderStatus.PROCESSING);
        Order failed = order("o2", OrderStatus.FAILED);
        when(orderRepository.findAwaitingChainVerdict(eq(OrderStatus.PROCESSING), any(), any(), anyInt()))
                .thenReturn(List.of(stuck));
        when(orderRepository.findAwaitingChainVerdict(eq(OrderStatus.FAILED), any(), any(), anyInt()))
                .thenReturn(List.of(failed));
        when(paymentService.reconcileOrder(any(Order.class)))
                .thenReturn(PaymentService.ReconcileOutcome.COMPLETED);

        watchdog.run();

        verify(paymentService).reconcileOrder(stuck);
        verify(paymentService).reconcileOrder(failed);
    }

    @Test
    void run_repairsCompletedOrdersMissingEntitlement() {
        Order withEntitlement = order("o1", OrderStatus.COMPLETED);
        Order missing = order("o2", OrderStatus.COMPLETED);
        when(orderRepository.findByStatusAndCompletedAtAfter(eq(OrderStatus.COMPLETED), any(), anyInt()))
                .thenReturn(List.of(withEntitlement, missing));
        when(entitlementRepository.findOrderIdsWithEntitlements(any()))
                .thenReturn(Set.of("o1"));

        watchdog.run();

        verify(paymentService).ensureEntitlement(missing);
        verify(paymentService, never()).ensureEntitlement(withEntitlement);
    }

    @Test
    void run_reconcileFailure_doesNotAbortTheCycle() {
        Order broken = order("o1", OrderStatus.PROCESSING);
        Order recoverable = order("o2", OrderStatus.PROCESSING);
        when(orderRepository.findAwaitingChainVerdict(eq(OrderStatus.PROCESSING), any(), any(), anyInt()))
                .thenReturn(List.of(broken, recoverable));
        when(paymentService.reconcileOrder(broken)).thenThrow(new RuntimeException("Horizon down"));
        when(paymentService.reconcileOrder(recoverable))
                .thenReturn(PaymentService.ReconcileOutcome.COMPLETED);

        // Must not throw, and must still process the second order.
        watchdog.run();

        verify(paymentService).reconcileOrder(recoverable);
        verify(orderRepository).scheduleReconciliation(eq("earnlumens"), eq("o1"), any());
        verify(orderRepository, never()).scheduleReconciliation(any(), eq("o2"), any());
    }

    // ─── PCI-01: orders without a verdict ───────────────────────

    @Test
    void run_unsettledOrder_isScheduledAgain_neverAbandoned() {
        Order old = order("o1", OrderStatus.PROCESSING);
        old.setExpiresAt(LocalDateTime.now(ZoneOffset.UTC).minusDays(40));
        when(orderRepository.findAwaitingChainVerdict(eq(OrderStatus.PROCESSING), any(), any(), anyInt())).thenReturn(List.of(old));
        when(paymentService.reconcileOrder(old)).thenReturn(PaymentService.ReconcileOutcome.IN_FLIGHT);

        watchdog.run();

        ArgumentCaptor<LocalDateTime> next = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(orderRepository).scheduleReconciliation(eq("earnlumens"), eq("o1"), next.capture());
        assertThat(next.getValue()).isBetween(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(59),
                LocalDateTime.now(ZoneOffset.UTC).plusMinutes(61));
    }

    /** Closing it already set when to look again, or that nobody has to: scheduling it here would undo that. */
    @ParameterizedTest
    @EnumSource(value = PaymentService.ReconcileOutcome.class, names = {"FINALIZED_NOT_ON_CHAIN", "CLOSED_NOT_UNANIMOUSLY"})
    void run_orderClosedAsUnpaid_isNotScheduledAgain(PaymentService.ReconcileOutcome closed) {
        Order unpaid = order("o1", OrderStatus.PROCESSING);
        when(orderRepository.findAwaitingChainVerdict(eq(OrderStatus.PROCESSING), any(), any(), anyInt())).thenReturn(List.of(unpaid));
        when(paymentService.reconcileOrder(unpaid)).thenReturn(closed);

        watchdog.run();

        verify(orderRepository, never()).scheduleReconciliation(any(), any(), any());
    }

    @Test
    void run_horizonUnreadable_stopsTheCycleAndKeepsTheRestForTheNext() {
        Order first = order("o1", OrderStatus.PROCESSING);
        Order second = order("o2", OrderStatus.PROCESSING);
        when(orderRepository.findAwaitingChainVerdict(eq(OrderStatus.PROCESSING), any(), any(), anyInt())).thenReturn(List.of(first, second));
        when(paymentService.reconcileOrder(first)).thenReturn(PaymentService.ReconcileOutcome.UNREADABLE);

        watchdog.run();

        verify(orderRepository).scheduleReconciliation(eq("earnlumens"), eq("o1"), any());
        verify(paymentService, never()).reconcileOrder(second);
    }

    @Test
    void run_reconcilesPlanOrdersToo() {
        PlanOrderDocument paid = new PlanOrderDocument();
        paid.setId("p1");
        paid.setStatus("PROCESSING");
        PlanOrderDocument pending = new PlanOrderDocument();
        pending.setId("p2");
        pending.setStatus("FAILED");
        when(planOrderService.findAwaitingChainVerdict(any(), any(), anyInt()))
                .thenReturn(List.of(paid, pending));
        when(planOrderService.reconcile(paid)).thenReturn(PaymentService.ReconcileOutcome.COMPLETED);
        when(planOrderService.reconcile(pending)).thenReturn(PaymentService.ReconcileOutcome.IN_FLIGHT);

        watchdog.run();

        verify(planOrderService, never()).scheduleReconciliation(eq("p1"), any());
        verify(planOrderService).scheduleReconciliation(eq("p2"), any());
    }

    @Test
    void run_expiredNotFinal_isScannedWhileAnyIsDue_thenPaused() {
        Order lost = order("o1", OrderStatus.EXPIRED);
        when(orderRepository.findExpiredToCheckAgain(any(), eq(true), anyInt()))
                .thenReturn(List.of(lost)).thenReturn(List.of());
        when(paymentService.reconcileOrder(lost)).thenReturn(PaymentService.ReconcileOutcome.COMPLETED);

        watchdog.run();
        watchdog.run();
        watchdog.run();

        verify(paymentService).reconcileOrder(lost);
        verify(orderRepository, times(2)).findExpiredToCheckAgain(any(), eq(true), anyInt());
    }

    @Test
    void run_reexaminationSwitchedOff_leavesOutOnlyTheOrdersWithoutVerdict() {
        watchdog = new PaymentReconciliationWatchdog(
                orderRepository, entitlementRepository, paymentService, planOrderService, lockService, false, 24);

        watchdog.run();

        verify(orderRepository, times(2)).findAwaitingChainVerdict(any(), any(), any(), anyInt());
        verify(planOrderService).findAwaitingChainVerdict(any(), any(), anyInt());
        verify(planOrderService).findExpiredToCheckAgain(any(), eq(false), anyInt());
        verify(orderRepository).findExpiredToCheckAgain(any(), eq(false), anyInt());
    }

    @Test
    void nextCheckDelay_growsWithAge_andNeverExceedsOneHour() {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        assertThat(PaymentReconciliationWatchdog.nextCheckDelay(now.plusMinutes(4), now)).isZero();
        assertThat(PaymentReconciliationWatchdog.nextCheckDelay(now.minusMinutes(14), now)).isZero();
        assertThat(PaymentReconciliationWatchdog.nextCheckDelay(now.minusMinutes(30), now)).hasMinutes(2);
        assertThat(PaymentReconciliationWatchdog.nextCheckDelay(now.minusHours(5), now)).hasMinutes(10);
        assertThat(PaymentReconciliationWatchdog.nextCheckDelay(now.minusYears(2), now)).hasHours(1);
        assertThat(PaymentReconciliationWatchdog.nextCheckDelay(null, now)).hasHours(1);
    }

    @Test
    void anOrderIsReported_whenItShouldHaveBeenSettled_evenIfAlreadyClosedOnAProof() {
        LocalDateTime window = LocalDateTime.of(2026, 12, 1, 10, 0);
        assertThat(PaymentReconciliationWatchdog.alertFrom(window, null)).isEqualTo(window.plusMinutes(15));
        assertThat(PaymentReconciliationWatchdog.alertFrom(window, window.plusMinutes(5)))
                .isEqualTo(window.plusMinutes(20).plusDays(1));
        assertThat(PaymentReconciliationWatchdog.alertFrom(null, null)).isBefore(window.minusYears(50));
    }

    @Test
    void run_entitlementRepairFailure_doesNotPropagate() {
        Order missing = order("o1", OrderStatus.COMPLETED);
        when(orderRepository.findByStatusAndCompletedAtAfter(eq(OrderStatus.COMPLETED), any(), anyInt()))
                .thenReturn(List.of(missing));
        when(entitlementRepository.findOrderIdsWithEntitlements(any())).thenReturn(Set.of());
        doThrow(new RuntimeException("Mongo down")).when(paymentService).ensureEntitlement(missing);

        watchdog.run();

        verify(paymentService).ensureEntitlement(missing);
    }

    @Test
    void run_entitlementScanFailure_doesNotStopTheReconciliation() {
        Order stuck = order("o1", OrderStatus.PROCESSING);
        when(orderRepository.findByStatusAndCompletedAtAfter(any(), any(), anyInt()))
                .thenThrow(new IllegalArgumentException("unmappable document"));
        when(orderRepository.findAwaitingChainVerdict(eq(OrderStatus.PROCESSING), any(), any(), anyInt()))
                .thenReturn(List.of(stuck));

        watchdog.run();

        verify(paymentService).reconcileOrder(stuck);
    }

    @Test
    void run_noWork_noRepairs() {
        watchdog.run();

        verify(paymentService, never()).reconcileOrder(any());
        verify(paymentService, never()).ensureEntitlement(any());
    }

    // ─── H5: backfill without a time window ─────────────────────

    private Order completed(String id, TargetType type, LocalDateTime completedAt) {
        Order o = order(id, OrderStatus.COMPLETED);
        o.setTargetType(type);
        o.setCompletedAt(completedAt);
        return o;
    }

    @Test
    void backfill_repairsA90DayOldOrder_scanStartsFromTheEpochNotFromALookback() {
        Order old = completed("o-old", TargetType.ENTRY, LocalDateTime.now(ZoneOffset.UTC).minusDays(90));
        when(orderRepository.findByStatusAndCompletedAtAfter(eq(OrderStatus.COMPLETED), any(), anyInt()))
                .thenReturn(List.of(old));
        when(entitlementRepository.findOrderIdsWithEntitlements(any())).thenReturn(Set.of());

        watchdog.run();

        ArgumentCaptor<LocalDateTime> after = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(orderRepository).findByStatusAndCompletedAtAfter(eq(OrderStatus.COMPLETED), after.capture(),
                eq(PaymentReconciliationWatchdog.BACKFILL_PAGE_SIZE));
        assertThat(after.getValue()).isBefore(LocalDateTime.of(1971, 1, 1, 0, 0));
        verify(paymentService).ensureEntitlement(old);
    }

    /** A cycle that falls between the completion of an order and its delivery is no failure to report. */
    @Test
    void backfill_orderCompletedJustNow_isDelivered_butNotReportedAsRepaired() {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        Order justNow = completed("o-now", TargetType.ENTRY, now);
        Order late = completed("o-late", TargetType.ENTRY, now.minusMinutes(5));
        when(orderRepository.findByStatusAndCompletedAtAfter(eq(OrderStatus.COMPLETED), any(), anyInt()))
                .thenReturn(List.of(late, justNow));
        when(paymentService.ensureEntitlement(any())).thenReturn(true);

        assertThat(watchdog.backfillMissingEntitlements()).isEqualTo(1);

        verify(paymentService).ensureEntitlement(justNow);
        verify(paymentService).ensureEntitlement(late);
    }

    @Test
    void backfill_isIdempotent_secondRunIsANoOpOnceTheEntitlementExists() {
        Order old = completed("o-old", TargetType.ENTRY, LocalDateTime.now(ZoneOffset.UTC).minusDays(90));
        when(orderRepository.findByStatusAndCompletedAtAfter(eq(OrderStatus.COMPLETED), any(), anyInt()))
                .thenReturn(List.of(old));
        when(entitlementRepository.findOrderIdsWithEntitlements(any()))
                .thenReturn(Set.of())          // first cycle: missing
                .thenReturn(Set.of("o-old"));  // second cycle: repaired

        watchdog.run();
        watchdog.run();

        verify(paymentService, times(1)).ensureEntitlement(old);
    }

    @Test
    void backfill_ignoresTipsAndPublishingOrders_whichHaveNoEntitlement() {
        LocalDateTime t = LocalDateTime.now(ZoneOffset.UTC).minusDays(30);
        when(orderRepository.findByStatusAndCompletedAtAfter(eq(OrderStatus.COMPLETED), any(), anyInt()))
                .thenReturn(List.of(
                        completed("tip", TargetType.TIP, t),
                        completed("fee", TargetType.PUBLISH_FEE, t),
                        completed("fast", TargetType.PUBLISH_FAST_PASS, t),
                        completed("coll", TargetType.COLLECTION, t)));
        when(entitlementRepository.findOrderIdsWithEntitlements(any())).thenReturn(Set.of());

        watchdog.run();

        verify(paymentService, times(1)).ensureEntitlement(any());
        verify(paymentService).ensureEntitlement(argThat(o -> "coll".equals(o.getId())));
    }

    // ─── What is paid and not marked as delivered ───────────────

    @Test
    void run_deliversWhateverIsNotMarkedAsDelivered_andOneThatFailsDoesNotHoldBackTheRest() {
        LocalDateTime t = LocalDateTime.now(ZoneOffset.UTC);
        List<Order> paid = List.of(completed("broken", TargetType.PUBLISH_FAST_PASS, t),
                completed("fee", TargetType.PUBLISH_FEE, t), completed("entry", TargetType.ENTRY, t));
        when(orderRepository.findPaidAndNotDelivered(anyInt())).thenReturn(paid);
        when(paymentService.ensureEntitlement(paid.getFirst())).thenThrow(new RuntimeException("space deleted"));

        watchdog.run();

        paid.forEach(order -> verify(paymentService).ensureEntitlement(order));
    }

    /** Paid before there was a mark. Its entitlement may have been revoked since: it is not given back. */
    @Test
    void run_onlyMarksTheOnesThatHaveTheirEntitlement() {
        Order old = completed("old", TargetType.ENTRY, LocalDateTime.now(ZoneOffset.UTC).minusDays(30));
        when(orderRepository.findPaidAndNotDelivered(anyInt())).thenReturn(List.of(old));
        when(entitlementRepository.findOrderIdsWithEntitlements(any())).thenReturn(Set.of("old"));

        watchdog.run();

        verify(orderRepository).markDelivered(any(), eq("old"), any());
        verify(paymentService, never()).ensureEntitlement(any());
    }

    @Test
    void runCycle_doesTheWorkEvenIfAnotherInstanceHoldsTheLease() {
        Order stuck = order("o1", OrderStatus.PROCESSING);
        when(lockService.tryAcquire(anyString(), any())).thenReturn(false);
        when(orderRepository.findAwaitingChainVerdict(eq(OrderStatus.PROCESSING), any(), any(), anyInt()))
                .thenReturn(List.of(stuck));

        watchdog.runCycle();

        verify(paymentService).reconcileOrder(stuck);
    }

    @Test
    void backfill_pagesForwardWithTheCursor_thenWrapsToTheEpoch() {
        int page = PaymentReconciliationWatchdog.BACKFILL_PAGE_SIZE;
        LocalDateTime t0 = LocalDateTime.of(2026, 1, 1, 0, 0);
        List<Order> fullPage = new java.util.ArrayList<>();
        for (int i = 0; i < page; i++) fullPage.add(completed("o" + i, TargetType.ENTRY, t0.plusMinutes(i)));
        List<Order> lastPage = List.of(completed("o-last", TargetType.ENTRY, t0.plusDays(1)));
        when(orderRepository.findByStatusAndCompletedAtAfter(eq(OrderStatus.COMPLETED), any(), anyInt()))
                .thenReturn(fullPage).thenReturn(lastPage).thenReturn(fullPage);
        when(entitlementRepository.findOrderIdsWithEntitlements(any())).thenAnswer(inv ->
                new java.util.HashSet<>((java.util.Collection<String>) inv.getArgument(0))); // all repaired already

        watchdog.run(); // page 1 → cursor = just before the last completedAt of the page
        watchdog.run(); // page 2 (short) → cursor wraps
        watchdog.run(); // starts over from the epoch

        ArgumentCaptor<LocalDateTime> after = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(orderRepository, times(3)).findByStatusAndCompletedAtAfter(eq(OrderStatus.COMPLETED), after.capture(), anyInt());
        assertThat(after.getAllValues().get(0)).isBefore(t0);
        assertThat(after.getAllValues().get(1)).isEqualTo(t0.plusMinutes(page - 1).minusNanos(1_000_000));
        assertThat(after.getAllValues().get(2)).isBefore(t0);
        verify(paymentService, never()).ensureEntitlement(any());
    }

    @Test
    void backfillMissingEntitlements_onDemand_walksTheWholeHistory() {
        int page = PaymentReconciliationWatchdog.BACKFILL_PAGE_SIZE;
        LocalDateTime t0 = LocalDateTime.of(2026, 1, 1, 0, 0);
        List<Order> fullPage = new java.util.ArrayList<>();
        for (int i = 0; i < page; i++) fullPage.add(completed("o" + i, TargetType.ENTRY, t0.plusMinutes(i)));
        Order missing = completed("o-missing", TargetType.ENTRY, t0.plusDays(1));
        when(orderRepository.findByStatusAndCompletedAtAfter(eq(OrderStatus.COMPLETED), any(), anyInt()))
                .thenReturn(fullPage).thenReturn(List.of(missing));
        when(entitlementRepository.findOrderIdsWithEntitlements(any())).thenAnswer(inv -> {
            java.util.Collection<String> ids = inv.getArgument(0);
            return ids.stream().filter(id -> !id.equals("o-missing")).collect(java.util.stream.Collectors.toSet());
        });

        when(paymentService.ensureEntitlement(missing)).thenReturn(true);

        int repaired = watchdog.backfillMissingEntitlements();

        assertThat(repaired).isEqualTo(1);
        verify(paymentService).ensureEntitlement(missing);
        verify(orderRepository, times(2)).findByStatusAndCompletedAtAfter(eq(OrderStatus.COMPLETED), any(), anyInt());
    }
}
