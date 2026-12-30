package org.earnlumens.mediastore.application.payment;

import com.mongodb.client.MongoClient;
import org.bson.Document;
import org.earnlumens.mediastore.application.payment.PaymentService.ReconcileOutcome;
import org.earnlumens.mediastore.application.payment.StellarTransactionService.ChainVerdict;
import org.earnlumens.mediastore.application.plan.PlanOrderService;
import org.earnlumens.mediastore.application.publishing.PublishingQueueService;
import org.earnlumens.mediastore.domain.media.dto.request.PreparePaymentRequest;
import org.earnlumens.mediastore.domain.media.dto.request.SubmitPaymentRequest;
import org.earnlumens.mediastore.domain.media.dto.response.SubmitPaymentResponse;
import org.earnlumens.mediastore.domain.media.model.Collection;
import org.earnlumens.mediastore.domain.media.model.CollectionStatus;
import org.earnlumens.mediastore.domain.media.model.Entry;
import org.earnlumens.mediastore.domain.media.model.EntryStatus;
import org.earnlumens.mediastore.domain.media.model.Order;
import org.earnlumens.mediastore.domain.media.model.OrderStatus;
import org.earnlumens.mediastore.domain.media.model.PaymentSplit;
import org.earnlumens.mediastore.domain.media.model.SplitRole;
import org.earnlumens.mediastore.domain.media.model.TargetType;
import org.earnlumens.mediastore.domain.media.repository.CollectionRepository;
import org.earnlumens.mediastore.domain.media.repository.EntryRepository;
import org.earnlumens.mediastore.infrastructure.billing.read.PlatformBillingConfigReadRepository;
import org.earnlumens.mediastore.infrastructure.config.CompletedTxHashIndexMigration;
import org.earnlumens.mediastore.infrastructure.config.CoreIndexMigration;
import org.earnlumens.mediastore.infrastructure.config.PlanOrderIndexMigration;
import org.earnlumens.mediastore.infrastructure.config.PlatformConfig;
import org.earnlumens.mediastore.infrastructure.config.StellarConfig;
import org.earnlumens.mediastore.infrastructure.external.admin.PlanApplyClient;
import org.earnlumens.mediastore.infrastructure.external.pricing.PriceSnapshot;
import org.earnlumens.mediastore.infrastructure.external.pricing.PriceUpdateMode;
import org.earnlumens.mediastore.infrastructure.external.pricing.XlmUsdPriceService;
import org.earnlumens.mediastore.infrastructure.lock.DistributedLockService;
import org.earnlumens.mediastore.infrastructure.persistence.media.adapter.EntitlementRepositoryImpl;
import org.earnlumens.mediastore.infrastructure.persistence.media.adapter.OrderRepositoryImpl;
import org.earnlumens.mediastore.infrastructure.persistence.media.mapper.EntitlementMapperImpl;
import org.earnlumens.mediastore.infrastructure.persistence.media.mapper.OrderMapperImpl;
import org.earnlumens.mediastore.infrastructure.persistence.media.repository.EntitlementMongoRepository;
import org.earnlumens.mediastore.infrastructure.persistence.media.repository.OrderMongoRepository;
import org.earnlumens.mediastore.infrastructure.persistence.payment.CompletedOrderClosing;
import org.earnlumens.mediastore.infrastructure.persistence.payment.CompletedTxHashIndex;
import org.earnlumens.mediastore.infrastructure.persistence.plan.PlanOrderDocument;
import org.earnlumens.mediastore.infrastructure.persistence.plan.PlanOrderMongoRepository;
import org.earnlumens.mediastore.infrastructure.tenant.read.TenantConfigService;
import org.earnlumens.mediastore.infrastructure.tenant.read.TenantReadModel;
import org.earnlumens.mediastore.support.EmbeddedMongoReplicaSet;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * I-05 / EL-PAY-001 — a Stellar transaction hash backs at most one COMPLETED
 * order, in every flow and through every path that completes one, under
 * simultaneous requests.
 *
 * <p>Real {@code mongod} in replica set; real {@link PaymentService},
 * {@link PaymentSubmissionCoordinator}, {@link PaymentReconciliationWatchdog},
 * {@link PlanOrderService}, order and entitlement repositories and index
 * migrations. The only stand-ins are what lives outside the service: the
 * Stellar network, the pricing feed, tenant configuration and the publishing
 * queue.
 *
 * <p>The two orders of each case carry the same hash and are driven to the
 * completing write together: a barrier inside the Stellar stand-in (or right
 * after the application-level replay check) releases both threads only once
 * both have passed every check that precedes the write. What decides is the
 * database.
 */
class TxHashAntiReplayIntegrationTest {

    private static final String TENANT = "earnlumens";
    private static final String BUYER = "buyer-1";
    private static final String SELLER = "seller-1";
    private static final String WALLET = "GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7";
    private static final String PLATFORM_WALLET = "GBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBFR7";
    private static final String REPLAY_REJECTED = "Transaction hash already used by a completed order";

    private static EmbeddedMongoReplicaSet mongo;
    private static MongoClient client;
    /** One database for the class: building its indexes once keeps the suite fast. */
    private static MongoTemplate template;

    private OrderRepositoryImpl orderRepository;
    private EntitlementRepositoryImpl entitlementRepository;
    private PlanOrderMongoRepository planRepository;
    private StellarTransactionService stellar;
    private PublishingQueueService publishingQueue;
    private EntryRepository entryRepository;
    private CollectionRepository collectionRepository;
    private TenantConfigService tenantConfigService;
    private PaymentService paymentService;
    private PlanOrderService planOrderService;
    private ExecutorService background;
    private ExecutorService callers;
    private String txHash;

    /** Releases the two competing threads together; a lone thread passes after a short wait. */
    private volatile CyclicBarrier barrier;

    /** Where the Stellar stand-in holds the threads: when submitting, or when confirming on-chain. */
    private volatile boolean meetOnSubmit;
    private volatile boolean meetOnChainConfirmation;

    @BeforeAll
    static void startMongod() {
        mongo = EmbeddedMongoReplicaSet.start();
        client = mongo.newClient();
        template = new MongoTemplate(client, "i05_" + UUID.randomUUID().toString().replace("-", ""));
        new CoreIndexMigration(template).run(null);
        new PlanOrderIndexMigration(template).run(null);
    }

    @AfterAll
    static void stopMongod() {
        if (client != null) client.close();
        if (mongo != null) mongo.close();
    }

    @BeforeEach
    void setUp() {
        for (String collection : List.of("orders", "plan_orders", "entitlements")) {
            template.getCollection(collection).deleteMany(new Document());
        }
        createUniqueIndexes();
        txHash = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
        background = Executors.newFixedThreadPool(4);
        callers = Executors.newFixedThreadPool(2);
        barrier = null;
        meetOnSubmit = true;
        meetOnChainConfirmation = false;
        wire();
    }

    @AfterEach
    void tearDown() {
        background.shutdownNow();
        callers.shutdownNow();
    }

    private void wire() {
        CompletedOrderClosing closing = new CompletedOrderClosing(template, 0);
        MongoRepositoryFactory factory = new MongoRepositoryFactory(template);
        orderRepository = spy(new OrderRepositoryImpl(
                factory.getRepository(OrderMongoRepository.class), new OrderMapperImpl(), template, closing));
        entitlementRepository = new EntitlementRepositoryImpl(
                factory.getRepository(EntitlementMongoRepository.class), new EntitlementMapperImpl(), template);
        planRepository = factory.getRepository(PlanOrderMongoRepository.class);

        stellar = mock(StellarTransactionService.class);
        when(stellar.submitTransaction(any())).thenAnswer(inv -> {
            if (meetOnSubmit) {
                meet();
            }
            return StellarTransactionService.SubmissionOutcome.SUBMITTED;
        });
        when(stellar.verifyTransactionOnChain(anyString(), any())).thenAnswer(inv -> {
            if (meetOnChainConfirmation) {
                meet();
            }
            return ChainVerdict.CONFIRMED;
        });
        when(stellar.isAccountActiveCached(anyString())).thenReturn(true);
        when(stellar.buildTransaction(anyString(), any(), anyList(), anyString())).thenAnswer(inv ->
                new StellarTransactionService.BuildResult("xdr", "integrity", UUID.randomUUID().toString()));

        publishingQueue = mock(PublishingQueueService.class);
        entryRepository = mock(EntryRepository.class);
        collectionRepository = mock(CollectionRepository.class);
        tenantConfigService = mock(TenantConfigService.class);
        XlmUsdPriceService priceService = mock(XlmUsdPriceService.class);
        when(priceService.getPrice()).thenReturn(new PriceSnapshot(
                new BigDecimal("0.40"), Instant.now(), "test", PriceUpdateMode.INITIAL_LOAD));
        PlatformConfig platformConfig = new PlatformConfig();
        platformConfig.setWallet(PLATFORM_WALLET);
        platformConfig.setFeePercent(new BigDecimal("10.00"));
        PlatformBillingConfigReadRepository billing = mock(PlatformBillingConfigReadRepository.class);
        when(billing.findById(any())).thenReturn(Optional.empty());

        paymentService = new PaymentService(entryRepository, collectionRepository, orderRepository,
                entitlementRepository, stellar, new StellarConfig(), platformConfig, priceService,
                tenantConfigService, null, null, publishingQueue);
        planOrderService = new PlanOrderService(planRepository, template, tenantConfigService, billing,
                stellar, new StellarConfig(), platformConfig, priceService, mock(PlanApplyClient.class), closing);
    }

    private void createUniqueIndexes() {
        new CompletedTxHashIndexMigration(template).run(null);
    }

    /** The state of a deployment whose migration did not run, or whose index was dropped. */
    private void dropUniqueIndexes() {
        for (String collection : CompletedTxHashIndex.collections()) {
            template.getCollection(collection).dropIndex(CompletedTxHashIndex.nameFor(collection));
        }
    }

    // ─── fixtures ──────────────────────────────────────────────

    /** Every path through which an {@code orders} document is completed. */
    enum ClosingPath { SUBMIT_SYNC, SUBMIT_ASYNC, WATCHDOG_RECONCILE }

    private Order order(TargetType type, OrderStatus status, String hash, int n) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        Order order = new Order();
        order.setTenantId(TENANT);
        order.setUserId(BUYER);
        order.setSellerId(SELLER);
        order.setTargetType(type);
        if (type == TargetType.COLLECTION) {
            order.setCollectionId("collection-" + n);
        } else {
            order.setEntryId("entry-" + n);
        }
        if (type == TargetType.ENTRY || type == TargetType.COLLECTION) {
            purchasable(type, n);
        }
        if (type == TargetType.PUBLISH_FEE || type == TargetType.PUBLISH_FAST_PASS) {
            order.setPublishEntityType("ENTRY");
            order.setPublishEntityId("entry-" + n);
            order.setPublishSpaceId("space-1");
        }
        order.setAmountXlm(new BigDecimal("5"));
        order.setBuyerWallet(WALLET);
        order.setMemo(type.name());
        order.setStatus(status);
        order.setStellarTxHash(hash);
        order.setCreatedAt(now);
        // PENDING: still inside its window. Anything else: stuck past window + grace.
        order.setExpiresAt(status == OrderStatus.PENDING ? now.plusMinutes(5) : now.minusMinutes(30));
        return orderRepository.save(order);
    }

    private PlanOrderDocument planOrder(String tenant, String status, String hash, boolean stuck) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        PlanOrderDocument order = new PlanOrderDocument();
        order.setTenantId(tenant);
        order.setOwnerOauthUserId(BUYER);
        order.setPeriod("MONTHLY");
        order.setAmountUsd(new BigDecimal("9.00"));
        order.setAmountXlm(new BigDecimal("22.5"));
        order.setStatus(status);
        order.setBuyerWallet(WALLET);
        order.setMemo("PRO 1M");
        order.setStellarTxHash(hash);
        order.setExpiresAt(stuck ? now.minusMinutes(30) : now.plusMinutes(5));
        return planRepository.save(order);
    }

    private void tenantOwnedByBuyer(String tenant) {
        TenantReadModel model = new TenantReadModel();
        model.setSubdomain(tenant);
        model.setOwnerOauthUserId(BUYER);
        model.setStatus("ACTIVE");
        when(tenantConfigService.findActiveBySubdomain(tenant)).thenReturn(Optional.of(model));
    }

    private void meet() {
        CyclicBarrier current = barrier;
        if (current == null) {
            return;
        }
        try {
            current.await(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            // Alone at the barrier (or the other thread failed earlier): go on.
        }
    }

    /** Both threads pass the application-level replay check before either writes. */
    private void meetAfterTheApplicationReplayCheck() {
        doAnswer(inv -> {
            Object alreadyConsumed = inv.callRealMethod();
            meet();
            return alreadyConsumed;
        }).when(orderRepository).existsCompletedByStellarTxHashExcludingOrder(anyString(), anyString());
    }

    /** Runs both calls at once; returns what each returned or threw. */
    private List<Object> together(Callable<Object> first, Callable<Object> second) throws Exception {
        barrier = new CyclicBarrier(2);
        List<Future<Object>> futures = new ArrayList<>();
        for (Callable<Object> call : List.of(first, second)) {
            futures.add(callers.submit(() -> {
                try {
                    return call.call();
                } catch (Exception e) {
                    return e;
                }
            }));
        }
        List<Object> results = new ArrayList<>();
        for (Future<Object> future : futures) {
            results.add(future.get(60, TimeUnit.SECONDS));
        }
        barrier = null;
        return results;
    }

    private OrderStatus statusOf(Order order) {
        return orderRepository.findByTenantIdAndId(TENANT, order.getId()).orElseThrow().getStatus();
    }

    private String statusOf(PlanOrderDocument order) {
        return planRepository.findById(order.getId()).orElseThrow().getStatus();
    }

    private long completedWith(String collection, String hash) {
        return template.getCollection(collection).countDocuments(
                new Document("status", "COMPLETED").append("stellarTxHash", hash));
    }

    private void awaitNoLongerProcessing(Order... orders) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
        while (Instant.now().isBefore(deadline)) {
            boolean settled = true;
            for (Order order : orders) {
                settled &= statusOf(order) != OrderStatus.PROCESSING;
            }
            if (settled) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("orders still PROCESSING after 30 s");
    }

    /** The effect of a completed payment happened exactly once, for the completed order. */
    private void assertSingleEffect(TargetType type, Order a, Order b) {
        Order winner = statusOf(a) == OrderStatus.COMPLETED ? a : b;
        long entitlements = template.getCollection("entitlements").countDocuments();
        switch (type) {
            case ENTRY, COLLECTION -> {
                assertThat(entitlements).isEqualTo(1);
                assertThat(entitlementRepository.findOrderIdsWithEntitlements(List.of(a.getId(), b.getId())))
                        .containsExactly(winner.getId());
            }
            case TIP -> assertThat(entitlements).isZero();
            case PUBLISH_FEE, PUBLISH_FAST_PASS -> {
                assertThat(entitlements).isZero();
                verify(publishingQueue, times(1)).applyPaymentEffect(any());
                verify(publishingQueue).applyPaymentEffect(
                        org.mockito.ArgumentMatchers.argThat(o -> o.getId().equals(winner.getId())));
            }
        }
    }

    // ─── orders: five targets × every closing path ─────────────

    @ParameterizedTest(name = "{0}")
    @EnumSource(TargetType.class)
    void twoOrdersWithTheSameHash_submittedTogether_sync_exactlyOneCompletes(TargetType type) throws Exception {
        assertExactlyOneCompletes(type, ClosingPath.SUBMIT_SYNC);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(TargetType.class)
    void twoOrdersWithTheSameHash_submittedTogether_async_exactlyOneCompletes(TargetType type) throws Exception {
        assertExactlyOneCompletes(type, ClosingPath.SUBMIT_ASYNC);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(TargetType.class)
    void twoOrdersWithTheSameHash_reconciledTogether_exactlyOneCompletes(TargetType type) throws Exception {
        assertExactlyOneCompletes(type, ClosingPath.WATCHDOG_RECONCILE);
    }

    private void assertExactlyOneCompletes(TargetType type, ClosingPath path) throws Exception {
        OrderStatus initial = path == ClosingPath.WATCHDOG_RECONCILE ? OrderStatus.PROCESSING : OrderStatus.PENDING;
        Order a = order(type, initial, txHash, 1);
        Order b = order(type, initial, txHash, 2);

        List<Object> results;
        OrderStatus loserStatus;
        switch (path) {
            case SUBMIT_SYNC -> {
                PaymentSubmissionCoordinator sync = new PaymentSubmissionCoordinator(paymentService, background, false);
                results = together(
                        () -> sync.submit(TENANT, BUYER, new SubmitPaymentRequest(a.getId(), "signed")),
                        () -> sync.submit(TENANT, BUYER, new SubmitPaymentRequest(b.getId(), "signed")));
                loserStatus = OrderStatus.FAILED;
                assertThat(results).filteredOn(r -> r instanceof SubmitPaymentResponse)
                        .singleElement()
                        .satisfies(r -> assertThat(((SubmitPaymentResponse) r).status()).isEqualTo("COMPLETED"));
                assertThat(results).filteredOn(r -> r instanceof Exception)
                        .singleElement()
                        .satisfies(r -> assertThat((Exception) r)
                                .isInstanceOf(IllegalStateException.class).hasMessage(REPLAY_REJECTED));
            }
            case SUBMIT_ASYNC -> {
                PaymentSubmissionCoordinator async = new PaymentSubmissionCoordinator(paymentService, background, true);
                results = together(
                        () -> async.submit(TENANT, BUYER, new SubmitPaymentRequest(a.getId(), "signed")),
                        () -> async.submit(TENANT, BUYER, new SubmitPaymentRequest(b.getId(), "signed")));
                assertThat(results).allSatisfy(r ->
                        assertThat(((SubmitPaymentResponse) r).status()).isEqualTo("PROCESSING"));
                awaitNoLongerProcessing(a, b);
                loserStatus = OrderStatus.FAILED;
            }
            default -> {
                meetAfterTheApplicationReplayCheck();
                results = together(
                        () -> paymentService.reconcileOrder(a),
                        () -> paymentService.reconcileOrder(b));
                loserStatus = OrderStatus.EXPIRED;
                assertThat(results).containsExactlyInAnyOrder(
                        ReconcileOutcome.COMPLETED, ReconcileOutcome.FINALIZED_NOT_ON_CHAIN);
            }
        }

        assertThat(List.of(statusOf(a), statusOf(b)))
                .containsExactlyInAnyOrder(OrderStatus.COMPLETED, loserStatus);
        assertThat(completedWith("orders", txHash)).isEqualTo(1);
        assertSingleEffect(type, a, b);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = TargetType.class, names = {"ENTRY", "COLLECTION"})
    void twoOrdersWithTheSameHash_reconciledByPrepareTogether_exactlyOneCompletes(TargetType type) throws Exception {
        Order a = order(type, OrderStatus.PROCESSING, txHash, 1);
        Order b = order(type, OrderStatus.PROCESSING, txHash, 2);
        purchasable(type, 1);
        purchasable(type, 2);
        meetAfterTheApplicationReplayCheck();

        List<Object> results = together(() -> paymentService.prepare(TENANT, BUYER, prepareRequest(type, 1)),
                () -> paymentService.prepare(TENANT, BUYER, prepareRequest(type, 2)));

        // The winner's prepare is told the content is already purchased; the
        // other one saw its stuck order closed and went on to a new purchase.
        assertThat(results).filteredOn(r -> r instanceof IllegalStateException
                        && "Content already purchased".equals(((Exception) r).getMessage()))
                .hasSize(1);
        assertThat(List.of(statusOf(a), statusOf(b)))
                .containsExactlyInAnyOrder(OrderStatus.COMPLETED, OrderStatus.EXPIRED);
        assertThat(completedWith("orders", txHash)).isEqualTo(1);
        assertSingleEffect(type, a, b);
    }

    private void purchasable(TargetType type, int n) {
        List<PaymentSplit> splits = List.of(new PaymentSplit(WALLET, SplitRole.SELLER, new BigDecimal("100.00")));
        if (type == TargetType.COLLECTION) {
            Collection collection = new Collection();
            collection.setId("collection-" + n);
            collection.setTenantId(TENANT);
            collection.setUserId(SELLER);
            collection.setPaid(true);
            collection.setStatus(CollectionStatus.PUBLISHED);
            collection.setPriceXlm(new BigDecimal("5"));
            collection.setPaymentSplits(splits);
            when(collectionRepository.findByTenantIdAndId(TENANT, "collection-" + n))
                    .thenReturn(Optional.of(collection));
        } else {
            Entry entry = new Entry();
            entry.setId("entry-" + n);
            entry.setTenantId(TENANT);
            entry.setUserId(SELLER);
            entry.setPaid(true);
            entry.setStatus(EntryStatus.PUBLISHED);
            entry.setPriceXlm(new BigDecimal("5"));
            entry.setPaymentSplits(splits);
            when(entryRepository.findByTenantIdAndId(TENANT, "entry-" + n)).thenReturn(Optional.of(entry));
        }
    }

    private PreparePaymentRequest prepareRequest(TargetType type, int n) {
        return type == TargetType.COLLECTION
                ? new PreparePaymentRequest(null, "collection-" + n, null, null, WALLET)
                : new PreparePaymentRequest("entry-" + n, null, null, null, WALLET);
    }

    @Test
    void oneOrderSubmittedWhileTheOtherIsReconciled_exactlyOneCompletes() throws Exception {
        Order submitted = order(TargetType.ENTRY, OrderStatus.PENDING, txHash, 1);
        Order stuck = order(TargetType.ENTRY, OrderStatus.PROCESSING, txHash, 2);
        // Both paths confirm the payment on-chain right before completing: hold them there.
        meetOnSubmit = false;
        meetOnChainConfirmation = true;
        PaymentSubmissionCoordinator sync = new PaymentSubmissionCoordinator(paymentService, background, false);

        together(() -> sync.submit(TENANT, BUYER, new SubmitPaymentRequest(submitted.getId(), "signed")),
                () -> paymentService.reconcileOrder(stuck));

        assertThat(List.of(statusOf(submitted), statusOf(stuck))).containsOnlyOnce(OrderStatus.COMPLETED);
        assertThat(completedWith("orders", txHash)).isEqualTo(1);
        assertSingleEffect(TargetType.ENTRY, submitted, stuck);
    }

    @Test
    void theWatchdogItself_completesOneAndExpiresTheOther() {
        Order a = order(TargetType.ENTRY, OrderStatus.PROCESSING, txHash, 1);
        Order b = order(TargetType.ENTRY, OrderStatus.FAILED, txHash, 2);
        DistributedLockService lock = mock(DistributedLockService.class);
        when(lock.tryAcquire(anyString(), any())).thenReturn(true);

        new PaymentReconciliationWatchdog(orderRepository, entitlementRepository, paymentService, planOrderService,
                lock, true, 24).run();

        assertThat(List.of(statusOf(a), statusOf(b)))
                .containsExactlyInAnyOrder(OrderStatus.COMPLETED, OrderStatus.EXPIRED);
        assertSingleEffect(TargetType.ENTRY, a, b);
    }

    // ─── retry after a rejection ───────────────────────────────

    @Test
    void retryAfterARejection_getsTheSameAnswer_andEndsTheOrder() throws Exception {
        Order a = order(TargetType.ENTRY, OrderStatus.PENDING, txHash, 1);
        Order b = order(TargetType.ENTRY, OrderStatus.PENDING, txHash, 2);
        PaymentSubmissionCoordinator sync = new PaymentSubmissionCoordinator(paymentService, background, false);
        together(() -> sync.submit(TENANT, BUYER, new SubmitPaymentRequest(a.getId(), "signed")),
                () -> sync.submit(TENANT, BUYER, new SubmitPaymentRequest(b.getId(), "signed")));
        Order loser = statusOf(a) == OrderStatus.FAILED ? a : b;
        Order rejected = orderRepository.findByTenantIdAndId(TENANT, loser.getId()).orElseThrow();

        // Even if the application-level check were blind to the winner, the
        // database refuses again and the order is closed for good.
        doAnswer(inv -> false).when(orderRepository)
                .existsCompletedByStellarTxHashExcludingOrder(anyString(), anyString());
        assertThat(paymentService.reconcileOrder(rejected)).isEqualTo(ReconcileOutcome.FINALIZED_NOT_ON_CHAIN);

        assertThat(statusOf(loser)).isEqualTo(OrderStatus.EXPIRED);
        assertThat(completedWith("orders", txHash)).isEqualTo(1);
        assertSingleEffect(TargetType.ENTRY, a, b);
    }

    @Test
    void hashesThatDifferOnlyInCase_areOnePayment() throws Exception {
        Order lower = order(TargetType.ENTRY, OrderStatus.PENDING, txHash, 1);
        Order upper = order(TargetType.ENTRY, OrderStatus.PENDING, txHash.toUpperCase(), 2);
        PaymentSubmissionCoordinator sync = new PaymentSubmissionCoordinator(paymentService, background, false);

        together(() -> sync.submit(TENANT, BUYER, new SubmitPaymentRequest(lower.getId(), "signed")),
                () -> sync.submit(TENANT, BUYER, new SubmitPaymentRequest(upper.getId(), "signed")));

        assertThat(List.of(statusOf(lower), statusOf(upper)))
                .containsExactlyInAnyOrder(OrderStatus.COMPLETED, OrderStatus.FAILED);
        assertThat(completedWith("orders", txHash)).isEqualTo(1);
        assertThat(completedWith("orders", txHash.toUpperCase())).isZero();
    }

    // ─── plan orders ───────────────────────────────────────────

    @Test
    void twoPlanOrdersWithTheSameHash_submittedTogether_exactlyOneCompletes() throws Exception {
        PlanOrderDocument a = planOrder("tenant-a", "PENDING", txHash, false);
        PlanOrderDocument b = planOrder("tenant-b", "PENDING", txHash, false);

        List<Object> results = together(
                () -> planOrderService.submit("tenant-a", BUYER, a.getId(), "signed"),
                () -> planOrderService.submit("tenant-b", BUYER, b.getId(), "signed"));

        assertThat(results).filteredOn(r -> r instanceof PlanOrderService.PlanOrderStatusResponse)
                .singleElement()
                .satisfies(r -> assertThat(((PlanOrderService.PlanOrderStatusResponse) r).status())
                        .isEqualTo("COMPLETED"));
        assertThat(results).filteredOn(r -> r instanceof Exception)
                .singleElement()
                .satisfies(r -> assertThat((Exception) r)
                        .isInstanceOf(IllegalStateException.class).hasMessage(REPLAY_REJECTED));
        assertThat(List.of(statusOf(a), statusOf(b))).containsExactlyInAnyOrder("COMPLETED", "FAILED");
        assertThat(completedWith("plan_orders", txHash)).isEqualTo(1);
    }

    @Test
    void twoPlanOrdersWithTheSameHash_reconciledByPrepareTogether_exactlyOneCompletes() throws Exception {
        PlanOrderDocument a = planOrder("tenant-a", "PROCESSING", txHash, false);
        PlanOrderDocument b = planOrder("tenant-b", "PROCESSING", txHash, false);
        tenantOwnedByBuyer("tenant-a");
        tenantOwnedByBuyer("tenant-b");
        // The lazy reconciliation has no application-level replay check at all:
        // both threads meet once the chain has confirmed the payment.
        meetOnChainConfirmation = true;

        together(() -> planOrderService.prepare("tenant-a", BUYER, "MONTHLY", WALLET),
                () -> planOrderService.prepare("tenant-b", BUYER, "MONTHLY", WALLET));

        assertThat(List.of(statusOf(a), statusOf(b))).containsExactlyInAnyOrder("COMPLETED", "EXPIRED");
        assertThat(completedWith("plan_orders", txHash)).isEqualTo(1);
    }

    // ─── started without the index: nothing is completed ───────

    @Test
    void withoutTheIndex_aConfirmedPaymentStaysProcessing_andIsCompletedOnceTheIndexExists() {
        dropUniqueIndexes();
        Order paid = order(TargetType.ENTRY, OrderStatus.PENDING, txHash, 1);
        PaymentSubmissionCoordinator sync = new PaymentSubmissionCoordinator(paymentService, background, false);

        SubmitPaymentResponse response = sync.submit(TENANT, BUYER, new SubmitPaymentRequest(paid.getId(), "signed"));

        // Not an error and not FAILED: the money is on-chain. The buyer polls.
        assertThat(response.status()).isEqualTo("PROCESSING");
        assertThat(statusOf(paid)).isEqualTo(OrderStatus.PROCESSING);
        assertThat(template.getCollection("entitlements").countDocuments()).isZero();

        // Reconciliation cannot complete it either, and leaves it untouched.
        template.getCollection("orders").updateOne(new Document("_id", new org.bson.types.ObjectId(paid.getId())),
                new Document("$set", new Document("expiresAt", new java.util.Date(0))));
        Order stuck = orderRepository.findByTenantIdAndId(TENANT, paid.getId()).orElseThrow();
        assertThat(paymentService.reconcileOrder(stuck)).isEqualTo(ReconcileOutcome.CLOSING_UNAVAILABLE);
        assertThat(statusOf(paid)).isEqualTo(OrderStatus.PROCESSING);

        createUniqueIndexes();
        DistributedLockService lock = mock(DistributedLockService.class);
        when(lock.tryAcquire(anyString(), any())).thenReturn(true);
        new PaymentReconciliationWatchdog(orderRepository, entitlementRepository, paymentService, planOrderService,
                lock, true, 24).run();

        assertThat(statusOf(paid)).isEqualTo(OrderStatus.COMPLETED);
        assertThat(entitlementRepository.findOrderIdsWithEntitlements(List.of(paid.getId())))
                .containsExactly(paid.getId());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = OrderStatus.class, names = {"PROCESSING", "FAILED"})
    void withoutTheIndex_prepareNeverRecyclesAPaidOrderIntoANewPurchase(OrderStatus status) {
        dropUniqueIndexes();
        Order paid = order(TargetType.ENTRY, status, txHash, 1);
        purchasable(TargetType.ENTRY, 1);

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> paymentService.prepare(TENANT, BUYER, prepareRequest(TargetType.ENTRY, 1)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("PAYMENT_IN_PROGRESS");

        assertThat(statusOf(paid)).isEqualTo(status);
        assertThat(template.getCollection("orders").countDocuments()).isEqualTo(1);
    }

    @Test
    void withoutTheIndex_aConfirmedPlanPaymentStaysProcessing_andIsCompletedOnceTheIndexExists() {
        dropUniqueIndexes();
        PlanOrderDocument paid = planOrder("tenant-a", "PENDING", txHash, false);
        tenantOwnedByBuyer("tenant-a");

        assertThat(planOrderService.submit("tenant-a", BUYER, paid.getId(), "signed").status())
                .isEqualTo("PROCESSING");
        assertThat(statusOf(paid)).isEqualTo("PROCESSING");

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> planOrderService.prepare("tenant-a", BUYER, "MONTHLY", WALLET))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("PAYMENT_IN_PROGRESS");
        assertThat(statusOf(paid)).isEqualTo("PROCESSING");
        assertThat(planRepository.count()).isEqualTo(1);

        createUniqueIndexes();
        // Recovering it is all this prepare does: no second purchase is opened (PCI-01).
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> planOrderService.prepare("tenant-a", BUYER, "MONTHLY", WALLET))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("PAYMENT_IN_PROGRESS");
        assertThat(planRepository.count()).isEqualTo(1);

        assertThat(statusOf(paid)).isEqualTo("COMPLETED");
        assertThat(completedWith("plan_orders", CompletedTxHashIndex.canonical(txHash))).isEqualTo(1);
    }
}
