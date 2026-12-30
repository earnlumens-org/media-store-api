package org.earnlumens.mediastore.application.payment;

import com.mongodb.client.MongoClient;
import org.bson.Document;
import org.earnlumens.mediastore.application.plan.PlanOrderService;
import org.earnlumens.mediastore.application.publishing.PublishingQueueService;
import org.earnlumens.mediastore.domain.media.dto.request.PrepareFastPassRequest;
import org.earnlumens.mediastore.domain.media.dto.request.PreparePaymentRequest;
import org.earnlumens.mediastore.domain.media.dto.request.PreparePublishFeeRequest;
import org.earnlumens.mediastore.domain.media.dto.request.PrepareTipRequest;
import org.earnlumens.mediastore.domain.media.dto.request.SubmitPaymentRequest;
import org.earnlumens.mediastore.domain.media.dto.response.PreparePaymentResponse;
import org.earnlumens.mediastore.domain.media.dto.response.SubmitPaymentResponse;
import org.earnlumens.mediastore.domain.media.model.Entry;
import org.earnlumens.mediastore.domain.media.model.EntryStatus;
import org.earnlumens.mediastore.domain.media.model.Order;
import org.earnlumens.mediastore.domain.media.model.OrderStatus;
import org.earnlumens.mediastore.domain.media.model.PaymentSplit;
import org.earnlumens.mediastore.domain.media.model.SplitRole;
import org.earnlumens.mediastore.domain.media.model.TargetType;
import org.earnlumens.mediastore.domain.media.repository.EntryRepository;
import org.earnlumens.mediastore.domain.publishing.model.PublishingEntityType;
import org.earnlumens.mediastore.domain.publishing.model.PublishingQueueItem;
import org.earnlumens.mediastore.domain.space.Space;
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
import org.earnlumens.mediastore.infrastructure.persistence.plan.PlanOrderDocument;
import org.earnlumens.mediastore.infrastructure.persistence.plan.PlanOrderMongoRepository;
import org.earnlumens.mediastore.infrastructure.stellar.HorizonServerPool;
import org.earnlumens.mediastore.infrastructure.tenant.read.TenantConfigService;
import org.earnlumens.mediastore.infrastructure.tenant.read.TenantReadModel;
import org.earnlumens.mediastore.support.EmbeddedMongoReplicaSet;
import org.earnlumens.mediastore.support.FakeStellarNetwork;
import org.earnlumens.mediastore.support.FakeStellarNetwork.SubmitMode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;
import org.stellar.sdk.AbstractTransaction;
import org.stellar.sdk.KeyPair;
import org.stellar.sdk.Network;
import org.stellar.sdk.Server;
import org.stellar.sdk.Transaction;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PCI-01 / PCI-02 end to end: a buyer, the payment services, the watchdog, a
 * real {@code mongod} and the real Stellar SDK against {@link FakeStellarNetwork}.
 *
 * <p>Each case checks the economic outcome — what the ledger charged the buyer
 * ({@link FakeStellarNetwork#paymentsBy}) against the access they ended with —
 * rather than the calls made on the way.
 */
class UnsettledPaymentsIntegrationTest {

    private static final String TENANT = "earnlumens";
    private static final String BUYER = "buyer-1";
    private static final String SELLER_WALLET = KeyPair.random().getAccountId();
    private static final String PLATFORM_WALLET = KeyPair.random().getAccountId();
    private static final Network NETWORK = new Network(FakeStellarNetwork.PASSPHRASE);

    private static EmbeddedMongoReplicaSet mongo;
    private static MongoClient client;
    private static MongoTemplate template;

    private final KeyPair wallet = KeyPair.random();
    private FakeStellarNetwork stellar;
    private OrderRepositoryImpl orders;
    private PlanOrderMongoRepository planOrders;
    private Runnable beforeListingPlans;
    private Runnable afterListingPlans;
    private EntitlementRepositoryImpl entitlements;
    private PaymentService payments;
    private PlanOrderService plans;
    private PlanApplyClient planApply;
    private PublishingQueueService publishingQueue;
    private PaymentReconciliationWatchdog watchdog;

    @BeforeAll
    static void startMongod() {
        mongo = EmbeddedMongoReplicaSet.start();
        client = mongo.newClient();
        template = new MongoTemplate(client, "pci01_" + UUID.randomUUID().toString().replace("-", ""));
        new CoreIndexMigration(template).run(null);
        new PlanOrderIndexMigration(template).run(null);
        new CompletedTxHashIndexMigration(template).run(null);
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
        stellar = new FakeStellarNetwork(3);
        CompletedOrderClosing closing = new CompletedOrderClosing(template, 0);
        MongoRepositoryFactory factory = new MongoRepositoryFactory(template);
        orders = new OrderRepositoryImpl(factory.getRepository(OrderMongoRepository.class),
                new OrderMapperImpl(), template, closing);
        entitlements = new EntitlementRepositoryImpl(factory.getRepository(EntitlementMongoRepository.class),
                new EntitlementMapperImpl(), template);
        beforeListingPlans = afterListingPlans = () -> { };
        Answer<Object> realPlanOrders = delegatesTo(factory.getRepository(PlanOrderMongoRepository.class));
        planOrders = mock(PlanOrderMongoRepository.class, call -> {
            if (!call.getMethod().getName().equals("findByTenantIdAndOwnerOauthUserIdAndStatusIn")) {
                return realPlanOrders.answer(call);
            }
            Runnable before = beforeListingPlans;
            Runnable after = afterListingPlans;
            beforeListingPlans = afterListingPlans = () -> { }; // once: what they run also lists
            before.run();
            Object listed = realPlanOrders.answer(call);
            after.run();
            return listed;
        });

        StellarConfig config = new StellarConfig();
        config.setNetworkPassphrase(FakeStellarNetwork.PASSPHRASE);
        StellarTransactionService stellarService =
                new StellarTransactionService(config, new HorizonServerPool(stellar.urls(), Server::new));
        EntryRepository entryRepository = mock(EntryRepository.class);
        when(entryRepository.findByTenantIdAndId(any(), anyString()))
                .thenAnswer(inv -> Optional.of(entry(inv.getArgument(1))));
        TenantReadModel tenant = new TenantReadModel();
        tenant.setSubdomain(TENANT);
        tenant.setOwnerOauthUserId(BUYER);
        tenant.setStatus("ACTIVE");
        TenantConfigService tenants = mock(TenantConfigService.class);
        when(tenants.findActiveBySubdomain(TENANT)).thenReturn(Optional.of(tenant));
        XlmUsdPriceService prices = mock(XlmUsdPriceService.class);
        when(prices.getPrice()).thenReturn(new PriceSnapshot(
                new BigDecimal("0.40"), Instant.now(), "test", PriceUpdateMode.INITIAL_LOAD));
        PlatformConfig platform = new PlatformConfig();
        platform.setWallet(PLATFORM_WALLET);
        platform.setFeePercent(new BigDecimal("10.00"));
        PlatformBillingConfigReadRepository billing = mock(PlatformBillingConfigReadRepository.class);
        when(billing.findById(any())).thenReturn(Optional.empty());
        planApply = mock(PlanApplyClient.class);
        publishingQueue = mock(PublishingQueueService.class);

        payments = new PaymentService(entryRepository, null, orders, entitlements, stellarService, config,
                platform, prices, tenants, null, null, publishingQueue);
        plans = new PlanOrderService(planOrders, template, tenants, billing, stellarService, config, platform,
                prices, planApply, closing);
        watchdog = newWatchdog();
    }

    @AfterEach
    void tearDown() {
        stellar.close();
    }

    private PaymentReconciliationWatchdog newWatchdog() {
        return newWatchdog(true);
    }

    private PaymentReconciliationWatchdog newWatchdog(boolean reexamineExpired) {
        DistributedLockService lock = mock(DistributedLockService.class);
        when(lock.tryAcquire(anyString(), any())).thenReturn(true);
        return new PaymentReconciliationWatchdog(orders, entitlements, payments, plans, lock, reexamineExpired, 24);
    }

    // ── a buyer ─────────────────────────────────────────────────

    private static Entry entry(String id) {
        Entry entry = new Entry();
        entry.setId(id);
        entry.setTenantId(TENANT);
        entry.setUserId("seller-1");
        entry.setPaid(true);
        entry.setStatus(EntryStatus.PUBLISHED);
        entry.setPriceXlm(new BigDecimal("5"));
        entry.setSellerWallet(SELLER_WALLET);
        entry.setPaymentSplits(List.of(new PaymentSplit(SELLER_WALLET, SplitRole.SELLER, new BigDecimal("100.00"))));
        return entry;
    }

    private PreparePaymentResponse prepare(KeyPair from) {
        return payments.prepare(TENANT, BUYER,
                new PreparePaymentRequest("entry-1", null, null, null, from.getAccountId()));
    }

    private static String sign(String unsignedXdr, KeyPair signer) {
        Transaction tx = (Transaction) AbstractTransaction.fromEnvelopeXdr(unsignedXdr, NETWORK);
        tx.sign(signer);
        return tx.toEnvelopeXdrBase64();
    }

    private SubmitPaymentResponse submit(PreparePaymentResponse prepared, KeyPair signer) {
        return payments.submit(TENANT, BUYER,
                new SubmitPaymentRequest(prepared.orderId(), sign(prepared.unsignedXdr(), signer)));
    }

    private OrderStatus statusOf(String orderId) {
        return orders.findByTenantIdAndId(TENANT, orderId).orElseThrow().getStatus();
    }

    private long accesses() {
        return template.getCollection("entitlements").countDocuments(new Document("status", "ACTIVE"));
    }

    /** Through the template, so that dates are converted exactly as the application converts them. */
    private void setOrder(String collection, String orderId, Document fields) {
        Update update = new Update();
        fields.forEach(update::set);
        assertThat(template.updateFirst(Query.query(Criteria.where("_id").is(orderId)), update, collection)
                .getMatchedCount()).isEqualTo(1);
    }

    private static LocalDateTime minutesAgo(long minutes) {
        return LocalDateTime.now(ZoneOffset.UTC).minusMinutes(minutes);
    }

    /** Lets the order's window elapse; also makes its next check due. */
    private void windowClosed(String orderId, long minutesAgo) {
        setOrder("orders", orderId,
                new Document("expiresAt", minutesAgo(minutesAgo)).append("nextReconcileAt", minutesAgo(1)));
    }

    /** An order left by the server going down right after taking the submission lock. */
    private PreparePaymentResponse orphanedInProcessing(boolean paid) {
        PreparePaymentResponse prepared = prepare(wallet);
        payments.lockAndVerify(TENANT, BUYER,
                new SubmitPaymentRequest(prepared.orderId(), sign(prepared.unsignedXdr(), wallet)));
        if (paid) {
            stellar.recordPaid(prepared.unsignedXdr());
        }
        setOrder("orders", prepared.orderId(), new Document("expiresAt", minutesAgo(10)));
        return prepared;
    }

    private String hashOf(String orderId) {
        return orders.findByTenantIdAndId(TENANT, orderId).orElseThrow().getStellarTxHash();
    }

    // ── PCI-01: outage at the decisive read ─────────────────────

    @Test
    void paidOrder_survivesAnOutageAtTheDecisiveRead_andIsRecovered() {
        String orderId = orphanedInProcessing(true).orderId();
        stellar.everyNode(n -> n.answersEverythingWith(503, "{}"));

        watchdog.run();
        assertThat(statusOf(orderId)).isEqualTo(OrderStatus.PROCESSING);
        assertThat(accesses()).isZero();

        stellar.everyNode(FakeStellarNetwork.Node::healthy);
        watchdog.run();
        assertThat(statusOf(orderId)).isEqualTo(OrderStatus.COMPLETED);
        assertThat(accesses()).isEqualTo(1);
        assertThat(stellar.paymentsBy(wallet.getAccountId())).isEqualTo(1);
    }

    @Test
    void paidOrder_survivesAnOutageOfDays_withTheWatchdogRunningAllAlong() {
        String orderId = orphanedInProcessing(true).orderId();
        stellar.everyNode(n -> n.answersEverythingWith(403, "{\"message\":\"API key expired\"}"));

        for (int hours = 1; hours <= 24 * 10; hours += 24) {
            windowClosed(orderId, hours * 60L);
            watchdog.run();
            assertThat(statusOf(orderId)).isEqualTo(OrderStatus.PROCESSING);
        }

        stellar.everyNode(FakeStellarNetwork.Node::healthy);
        windowClosed(orderId, 24 * 10 * 60L);
        watchdog.run();
        assertThat(statusOf(orderId)).isEqualTo(OrderStatus.COMPLETED);
        assertThat(accesses()).isEqualTo(1);
    }

    @Test
    void paidOrder_isNotClosedByNodesThatHaveNotCaughtUp() {
        String orderId = orphanedInProcessing(true).orderId();
        stellar.everyNode(n -> n.stuckSince(Instant.now().minus(30, ChronoUnit.MINUTES)));

        watchdog.run();
        assertThat(statusOf(orderId)).isEqualTo(OrderStatus.PROCESSING);
        assertThatThrownBy(() -> prepare(wallet)).hasMessage("PAYMENT_IN_PROGRESS");

        stellar.everyNode(FakeStellarNetwork.Node::healthy);
        watchdog.run();
        assertThat(statusOf(orderId)).isEqualTo(OrderStatus.COMPLETED);
    }

    @Test
    void unpaidOrder_isClosedOnProof_andTheBuyerCanBuyAgain() {
        String orderId = orphanedInProcessing(false).orderId();

        watchdog.run();
        assertThat(statusOf(orderId)).isEqualTo(OrderStatus.EXPIRED);
        assertThat(orders.findByTenantIdAndId(TENANT, orderId).orElseThrow().getChainVerdictAt()).isNotNull();
        assertThat(accesses()).isZero();

        assertThat(submit(prepare(wallet), wallet).status()).isEqualTo("COMPLETED");
        assertThat(accesses()).isEqualTo(1);
        assertThat(stellar.paymentsBy(wallet.getAccountId())).isEqualTo(1);
    }

    @Test
    void submissionThatCannotBeConfirmed_isReportedAsInProgress_andCompletedInTheNextCycle() {
        PreparePaymentResponse prepared = prepare(wallet);
        stellar.everyNode(n -> n.answersLookupsWith(503, "{}"));

        assertThat(submit(prepared, wallet).status()).isEqualTo("PROCESSING");
        assertThat(accesses()).isZero();
        assertThatThrownBy(() -> prepare(wallet)).hasMessage("PAYMENT_IN_PROGRESS");

        // No need to wait for the window to close: the order was released to the watchdog.
        stellar.everyNode(FakeStellarNetwork.Node::healthy);
        watchdog.run();
        assertThat(statusOf(prepared.orderId())).isEqualTo(OrderStatus.COMPLETED);
        assertThat(accesses()).isEqualTo(1);
    }

    // ── PCI-02: the buyer retries ───────────────────────────────

    @Test
    void refusedPurchase_isRetriedAtOnce_andPaidOnce() {
        stellar.onSubmit(SubmitMode.REFUSE);
        PreparePaymentResponse refused = prepare(wallet);
        assertThatThrownBy(() -> submit(refused, wallet)).hasMessageContaining("rejected");
        assertThat(statusOf(refused.orderId())).isEqualTo(OrderStatus.FAILED);

        stellar.onSubmit(SubmitMode.APPLY);
        assertThat(submit(prepare(wallet), wallet).status()).isEqualTo("COMPLETED");

        // The refused one is watched until its verdict, not dropped by the retry.
        assertThat(statusOf(refused.orderId())).isEqualTo(OrderStatus.FAILED);
        windowClosed(refused.orderId(), 10);
        watchdog.run();
        assertThat(statusOf(refused.orderId())).isEqualTo(OrderStatus.EXPIRED);
        assertThat(stellar.paymentsBy(wallet.getAccountId())).isEqualTo(1);
        assertThat(accesses()).isEqualTo(1);
    }

    @Test
    void refusedPurchase_thatIsAppliedAnyway_isRecovered_andTheRetryChargesNothing() throws Exception {
        stellar.onSubmit(SubmitMode.REFUSE);
        PreparePaymentResponse refused = prepare(wallet);
        assertThatThrownBy(() -> submit(refused, wallet)).hasMessageContaining("rejected");
        Thread.sleep(1_100); // built in the same second it would be the very same transaction
        PreparePaymentResponse retry = prepare(wallet);

        // The first one reaches the ledger after the retry was built: same sequence number.
        stellar.recordPaid(refused.unsignedXdr());
        stellar.onSubmit(SubmitMode.APPLY);
        assertThatThrownBy(() -> submit(retry, wallet)).hasMessageContaining("rejected");

        watchdog.run();
        assertThat(statusOf(refused.orderId())).isEqualTo(OrderStatus.COMPLETED);
        assertThat(stellar.paymentsBy(wallet.getAccountId())).isEqualTo(1);
        assertThat(accesses()).isEqualTo(1);
        assertThatThrownBy(() -> prepare(wallet)).hasMessage("Content already purchased");
    }

    @Test
    void retryThatCouldChargeTwice_isNotEvenOffered() {
        stellar.onSubmit(SubmitMode.REFUSE);
        PreparePaymentResponse refused = prepare(wallet);
        assertThatThrownBy(() -> submit(refused, wallet)).hasMessageContaining("rejected");

        // From another wallet nothing excludes the first payment.
        KeyPair otherWallet = KeyPair.random();
        assertThatThrownBy(() -> prepare(otherWallet)).hasMessage("PAYMENT_IN_PROGRESS");

        // The account already moved on, yet the payment is not visible: it may be that very payment.
        stellar.useNextSequence(wallet.getAccountId());
        assertThatThrownBy(() -> prepare(wallet)).hasMessage("PAYMENT_IN_PROGRESS");
        assertThat(template.getCollection("orders").countDocuments()).isEqualTo(1);

        // Once it is settled as unpaid, any wallet can buy.
        windowClosed(refused.orderId(), 10);
        assertThat(submitWith(otherWallet).status()).isEqualTo("COMPLETED");
        assertThat(accesses()).isEqualTo(1);
    }

    private SubmitPaymentResponse submitWith(KeyPair from) {
        stellar.onSubmit(SubmitMode.APPLY);
        return submit(prepare(from), from);
    }

    @Test
    void failedForLackOfFunds_isFinalAtOnce_andRetriedWithAnyWallet() {
        stellar.onSubmit(SubmitMode.FAIL_ON_LEDGER);
        PreparePaymentResponse failed = prepare(wallet);
        assertThatThrownBy(() -> submit(failed, wallet)).hasMessageContaining("rejected");

        assertThat(submitWith(KeyPair.random()).status()).isEqualTo("COMPLETED");
        assertThat(statusOf(failed.orderId())).isEqualTo(OrderStatus.EXPIRED);
        assertThat(stellar.paymentsBy(wallet.getAccountId())).isZero();
        assertThat(accesses()).isEqualTo(1);
    }

    /** The scenario of PCI-02: the payment is only queued when the confirmation gives up. */
    @Test
    void paymentStillInTheQueue_blocksTheRetry_andIsDeliveredWhenItIsApplied() {
        stellar.onSubmit(SubmitMode.QUEUE_THEN_TIMEOUT);
        PreparePaymentResponse prepared = prepare(wallet);
        assertThat(submit(prepared, wallet).status()).isEqualTo("PROCESSING"); // ~18 s: every confirmation attempt

        assertThatThrownBy(() -> prepare(wallet)).hasMessage("PAYMENT_IN_PROGRESS");
        assertThatThrownBy(() -> prepare(KeyPair.random())).hasMessage("PAYMENT_IN_PROGRESS");

        stellar.onSubmit(SubmitMode.APPLY);
        stellar.applyQueued();
        watchdog.run();
        assertThat(statusOf(prepared.orderId())).isEqualTo(OrderStatus.COMPLETED);
        assertThat(stellar.paymentsBy(wallet.getAccountId())).isEqualTo(1);
        assertThat(accesses()).isEqualTo(1);
    }

    @Test
    void appliedButAnsweredWithATimeout_isConfirmedOnTheSpot() {
        stellar.onSubmit(SubmitMode.APPLY_THEN_TIMEOUT);

        assertThat(submit(prepare(wallet), wallet).status()).isEqualTo("COMPLETED");
        assertThat(accesses()).isEqualTo(1);
    }

    // ── BLQ-01: a false proof of absence ────────────────────────

    @Test
    void paidOrder_isNotClosedByOneWrongNodeAndOneThatIsBehind() {
        String orderId = orphanedInProcessing(true).orderId();
        stellar.node(0).hidesTransactions();
        stellar.node(1).stuckSince(Instant.now().minus(30, ChronoUnit.MINUTES));
        stellar.node(2).answersEverythingWith(503, "{}");

        watchdog.run();
        assertThat(statusOf(orderId)).isEqualTo(OrderStatus.PROCESSING);
        assertThatThrownBy(() -> prepare(wallet)).hasMessage("PAYMENT_IN_PROGRESS");

        stellar.everyNode(FakeStellarNetwork.Node::healthy);
        watchdog.run();
        assertThat(statusOf(orderId)).isEqualTo(OrderStatus.COMPLETED);
        assertThat(accesses()).isEqualTo(1);
        assertThat(stellar.paymentsBy(wallet.getAccountId())).isEqualTo(1);
    }

    /** The one case left: two providers affirm at once a false state of the account, and the third is down. */
    private void twoNodesDenyThePayment() {
        stellar.node(0).statesThatNothingHappened();
        stellar.node(1).statesThatNothingHappened();
        stellar.node(2).answersEverythingWith(503, "{}");
    }

    private void closedMinutesAgo(String collection, String orderId, long minutes) {
        setOrder(collection, orderId, new Document("chainVerdictAt", minutesAgo(minutes))
                .append("nextReconcileAt", minutesAgo(1)));
    }

    /** Also with the re-examination of old orders switched off: this is not one of them. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void paidOrderClosedOnAFalseProof_isRecoveredAtTheNextLook(boolean reexamineExpired) {
        String orderId = orphanedInProcessing(true).orderId();
        twoNodesDenyThePayment();
        newWatchdog(reexamineExpired).run();
        assertThat(statusOf(orderId)).isEqualTo(OrderStatus.EXPIRED);
        assertThat(accesses()).isZero();

        stellar.everyNode(FakeStellarNetwork.Node::healthy);
        newWatchdog(reexamineExpired).run();
        assertThat(statusOf(orderId)).as("not due yet").isEqualTo(OrderStatus.EXPIRED);
        closedMinutesAgo("orders", orderId, 61);
        newWatchdog(reexamineExpired).run();

        assertThat(statusOf(orderId)).isEqualTo(OrderStatus.COMPLETED);
        assertThat(accesses()).isEqualTo(1);
        assertThat(stellar.paymentsBy(wallet.getAccountId())).isEqualTo(1);
        assertThat(orders.findByTenantIdAndId(TENANT, orderId).orElseThrow().getChainVerdictAt()).isNull();
    }

    @Test
    void paidOrderClosedOnAFalseProof_isDeliveredIfTheBuyerComesBackFirst_insteadOfChargingAgain() {
        String orderId = orphanedInProcessing(true).orderId();
        twoNodesDenyThePayment();
        watchdog.run();
        assertThat(statusOf(orderId)).isEqualTo(OrderStatus.EXPIRED);

        stellar.everyNode(FakeStellarNetwork.Node::healthy);
        assertThatThrownBy(() -> prepare(wallet)).hasMessage("Content already purchased");

        assertThat(statusOf(orderId)).isEqualTo(OrderStatus.COMPLETED);
        assertThat(accesses()).isEqualTo(1);
        assertThat(stellar.paymentsBy(wallet.getAccountId())).isEqualTo(1);
    }

    // ── OBS-R3-NB-02: closed on the word of two nodes, and the buyer pays again ─

    private static final KeyPair OTHER_WALLET = KeyPair.random();

    private static Arguments named(String name, Consumer<UnsettledPaymentsIntegrationTest> deny, boolean sameWallet) {
        return Arguments.of(Named.of(name, deny), sameWallet);
    }

    /** Every way two providers can be wrong at once about a payment that the third one cannot tell. */
    static Stream<Arguments> falseProofs() {
        return Stream.of(true, false).flatMap(sameWallet -> Stream.of(
                named("the number is unused", test -> {
                    test.twoNodesDenyThePayment();
                    if (sameWallet) {
                        nextSecond();
                    }
                }, sameWallet),
                named("the number is unused, and the first node has replicas of different height", test -> {
                    test.stellar.node(0).answersTheNextAccountFromAReplicaStuckSince(
                            Instant.now().minus(30, ChronoUnit.MINUTES));
                    test.stellar.node(1).statesThatNothingHappened();
                    test.stellar.node(2).statesThatNothingHappened();
                }, sameWallet),
                named("another transaction used the number", test -> {
                    test.stellar.node(0).blamesAnotherTransaction();
                    test.stellar.node(1).blamesAnotherTransaction();
                    test.stellar.node(2).answersEverythingWith(503, "{}");
                }, sameWallet)));
    }

    /** Two transactions built in the same second, with the same number and amount, would be the very same one. */
    private static void nextSecond() {
        try {
            Thread.sleep(1_100);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    static Stream<Arguments> everyPaymentAndFalseProof() {
        return Stream.concat(repeatablePayments(),
                        Stream.of(repeatable("purchase", UnsettledPaymentsIntegrationTest::prepare)))
                .flatMap(payment -> falseProofs().map(proof ->
                        Arguments.of(payment.get()[0], proof.get()[0], proof.get()[1])));
    }

    private long charged() {
        return stellar.paymentsBy(wallet.getAccountId()) + stellar.paymentsBy(OTHER_WALLET.getAccountId());
    }

    /** What the buyer pays again is either refused here or refused by the network: they are charged once. */
    @ParameterizedTest(name = "{0}: {1}; same wallet: {2}")
    @MethodSource("everyPaymentAndFalseProof")
    void paidOrder_isNotChargedAgain_howeverTwoNodesDenyIt(
            BiFunction<UnsettledPaymentsIntegrationTest, KeyPair, PreparePaymentResponse> prepare,
            Consumer<UnsettledPaymentsIntegrationTest> deny, boolean sameWallet) {
        String paid = paidInDoubt(prepare);
        KeyPair payer = sameWallet ? wallet : OTHER_WALLET;
        deny.accept(this);

        assertThatThrownBy(() -> submit(prepare.apply(this, payer), payer))
                .hasMessageMatching("PAYMENT_IN_PROGRESS|.*rejected.*");
        assertThat(statusOf(paid)).as("the nodes did close it").isEqualTo(OrderStatus.EXPIRED);
        assertThat(charged()).isEqualTo(1);

        stellar.everyNode(FakeStellarNetwork.Node::healthy);
        assertThatThrownBy(() -> prepare.apply(this, payer))
                .satisfies(told -> assertThat(told.getMessage())
                        .isIn("Content already purchased", PaymentService.PREVIOUS_PAYMENT_COMPLETED));
        assertThat(statusOf(paid)).isEqualTo(OrderStatus.COMPLETED);
        assertThat(charged()).isEqualTo(1);
    }

    private String planPaidInDoubt() {
        PlanOrderService.PreparePlanResponse prepared =
                plans.prepare(TENANT, BUYER, "MONTHLY", wallet.getAccountId());
        stellar.recordPaid(prepared.unsignedXdr());
        setOrder("plan_orders", prepared.orderId(), new Document("status", "PROCESSING")
                .append("signedXdr", sign(prepared.unsignedXdr(), wallet)).append("expiresAt", minutesAgo(10)));
        return prepared.orderId();
    }

    private PlanOrderService.PlanOrderStatusResponse buyPlan(KeyPair payer) {
        PlanOrderService.PreparePlanResponse prepared =
                plans.prepare(TENANT, BUYER, "MONTHLY", payer.getAccountId());
        return plans.submit(TENANT, BUYER, prepared.orderId(), sign(prepared.unsignedXdr(), payer));
    }

    @ParameterizedTest(name = "{0}; same wallet: {1}")
    @MethodSource("falseProofs")
    void paidPlan_isNotChargedAgain_howeverTwoNodesDenyIt(
            Consumer<UnsettledPaymentsIntegrationTest> deny, boolean sameWallet) {
        String paid = planPaidInDoubt();
        KeyPair payer = sameWallet ? wallet : OTHER_WALLET;
        deny.accept(this);

        assertThatThrownBy(() -> buyPlan(payer)).hasMessageMatching("PAYMENT_IN_PROGRESS|.*rejected.*");
        assertThat(planStatus(paid)).as("the nodes did close it").isEqualTo("EXPIRED");
        assertThat(charged()).isEqualTo(1);

        stellar.everyNode(FakeStellarNetwork.Node::healthy);
        assertThatThrownBy(() -> buyPlan(payer)).hasMessage("PAYMENT_IN_PROGRESS");
        assertThat(planStatus(paid)).isEqualTo("COMPLETED");
        assertThat(charged()).isEqualTo(1);
    }

    /** Signed before the nodes closed the first one: nobody compared the two, so it is done before charging. */
    @Test
    void anOrderPreparedBeforeAnotherWasClosedOnAFalseProof_isNotCharged() {
        PreparePaymentResponse second = prepare(OTHER_WALLET);
        setOrder("orders", second.orderId(), new Document("status", "EXPIRED"));
        String paid = orphanedInProcessing(true).orderId();
        setOrder("orders", second.orderId(), new Document("status", "PENDING"));
        PlanOrderService.PreparePlanResponse secondPlan =
                plans.prepare(TENANT, BUYER, "MONTHLY", OTHER_WALLET.getAccountId());
        setOrder("plan_orders", secondPlan.orderId(), new Document("status", "EXPIRED"));
        String paidPlan = planPaidInDoubt();
        setOrder("plan_orders", secondPlan.orderId(), new Document("status", "PENDING"));
        twoNodesDenyThePayment();
        watchdog.run();
        assertThat(statusOf(paid)).isEqualTo(OrderStatus.EXPIRED);
        assertThat(planStatus(paidPlan)).isEqualTo("EXPIRED");

        assertThatThrownBy(() -> submit(second, OTHER_WALLET)).hasMessage("PAYMENT_IN_PROGRESS");
        assertThatThrownBy(() -> plans.submit(TENANT, BUYER, secondPlan.orderId(),
                sign(secondPlan.unsignedXdr(), OTHER_WALLET))).hasMessage("PAYMENT_IN_PROGRESS");
        assertThat(stellar.paymentsBy(OTHER_WALLET.getAccountId())).isZero();
    }

    /** The price of the rule: who did not pay buys again at once, unless a node is missing and the wallet is another. */
    @Test
    void unpaidOrder_isPaidAgainAtOnce_andWithANodeMissingOnlyFromTheSameWallet() {
        orphanedInProcessing(false);
        stellar.node(2).answersEverythingWith(503, "{}");
        assertThatThrownBy(() -> prepare(OTHER_WALLET)).hasMessage("PAYMENT_IN_PROGRESS");

        assertThat(submit(prepare(wallet), wallet).status()).isEqualTo("COMPLETED");
        assertThat(charged()).isEqualTo(1);
        assertThat(accesses()).isEqualTo(1);
    }

    @ParameterizedTest(name = "the node comes back: {0}")
    @ValueSource(booleans = {true, false})
    void unpaidOrder_isPaidFromAnotherWallet_asSoonAsEveryNodeAnswers_orWhenTheClosingIsFinal(boolean nodeComesBack) {
        String unpaid = orphanedInProcessing(false).orderId();
        stellar.node(2).answersEverythingWith(503, "{}");
        assertThatThrownBy(() -> prepare(OTHER_WALLET)).hasMessage("PAYMENT_IN_PROGRESS");

        if (nodeComesBack) {
            stellar.node(2).healthy();
        } else {
            closedMinutesAgo("orders", unpaid, 24 * 60 + 1);
        }
        assertThat(submit(prepare(OTHER_WALLET), OTHER_WALLET).status()).isEqualTo("COMPLETED");
        assertThat(charged()).isEqualTo(1);
        assertThat(accesses()).isEqualTo(1);
    }

    @Test
    void unpaidOrder_isClosedForGoodAfterADay_andNeverAskedAboutAgain() {
        String orderId = orphanedInProcessing(false).orderId();
        watchdog.run();
        closedMinutesAgo("orders", orderId, 61);
        newWatchdog().run();
        assertThat(orders.findByTenantIdAndId(TENANT, orderId).orElseThrow().getNextReconcileAt())
                .isAfter(minutesAgo(-22 * 60));
        closedMinutesAgo("orders", orderId, 24 * 60 + 1);
        newWatchdog().run();

        Order closed = orders.findByTenantIdAndId(TENANT, orderId).orElseThrow();
        assertThat(closed.getStatus()).isEqualTo(OrderStatus.EXPIRED);
        assertThat(closed.getNextReconcileAt()).isNull();
        assertThat(closed.getChainVerdictAt()).as("when it was first proven").isBefore(minutesAgo(24 * 60));
        int lookups = stellar.node(0).lookups();
        newWatchdog().run();
        prepare(wallet);
        assertThat(stellar.node(0).lookups()).isEqualTo(lookups);
    }

    @Test
    void planClosedOnAFalseProof_isRecoveredAndApplied_andOneClosedForGoodIsNotReopened() {
        String paid = planPaidButUnconfirmed();
        setOrder("plan_orders", paid, new Document("expiresAt", minutesAgo(10)));
        stellar.everyNode(FakeStellarNetwork.Node::healthy);
        twoNodesDenyThePayment();
        watchdog.run();
        assertThat(planStatus(paid)).isEqualTo("EXPIRED");

        stellar.everyNode(FakeStellarNetwork.Node::healthy);
        closedMinutesAgo("plan_orders", paid, 61);
        newWatchdog(false).run();
        assertThat(planStatus(paid)).isEqualTo("COMPLETED");
        verify(planApply, atLeastOnce()).apply(paid);

        setOrder("plan_orders", paid, new Document("status", "EXPIRED")
                .append("chainVerdictAt", minutesAgo(60)).append("nextReconcileAt", null));
        assertThatThrownBy(() -> plans.reconcile(planOrders.findById(paid).orElseThrow()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** The nodes that answer deny the payment, but another thread confirmed it first: its word prevails. */
    @Test
    void whoeverLosesTheClosingToACompletion_doesNotOfferToPayAgain() {
        Order stale = orders.findByTenantIdAndId(TENANT, orphanedInProcessing(true).orderId()).orElseThrow();
        String planId = planPaidButUnconfirmed();
        setOrder("plan_orders", planId, new Document("expiresAt", minutesAgo(10)));
        PlanOrderDocument stalePlan = planOrders.findById(planId).orElseThrow();
        stellar.everyNode(FakeStellarNetwork.Node::healthy);
        watchdog.run();
        twoNodesDenyThePayment();

        assertThat(payments.reconcileOrder(stale)).isEqualTo(PaymentService.ReconcileOutcome.COMPLETED);
        assertThat(plans.reconcile(stalePlan)).isEqualTo(PaymentService.ReconcileOutcome.COMPLETED);
        assertThat(statusOf(stale.getId())).isEqualTo(OrderStatus.COMPLETED);
        assertThat(planStatus(planId)).isEqualTo("COMPLETED");
    }

    // ── orders closed by the version that had the defect ────────

    private String expiredByTheOldVersion(boolean paid, long daysAgo) {
        String orderId = orphanedInProcessing(paid).orderId();
        setOrder("orders", orderId, new Document("status", "EXPIRED")
                .append("expiresAt", minutesAgo(daysAgo * 24 * 60)));
        return orderId;
    }

    @Test
    void lostPaymentsOfThePast_areFoundAndDelivered() {
        String paid = expiredByTheOldVersion(true, 200);

        watchdog.run();

        assertThat(statusOf(paid)).isEqualTo(OrderStatus.COMPLETED);
        assertThat(accesses()).isEqualTo(1);
    }

    @Test
    void unpaidOrdersOfThePast_areSettledOnce() {
        String unpaid = expiredByTheOldVersion(false, 200);

        watchdog.run();
        assertThat(statusOf(unpaid)).isEqualTo(OrderStatus.EXPIRED);
        int lookups = stellar.node(0).lookups();
        newWatchdog().run();

        assertThat(stellar.node(0).lookups()).isEqualTo(lookups);
        assertThat(accesses()).isZero();
    }

    /** The history each provider of production keeps: past 90 days only one can show what used the sequence number. */
    @Test
    void unpaidOrderOlderThanTheHistoryOfTheNodes_waitsForAnotherProvider() {
        String unpaid = expiredByTheOldVersion(false, 200);
        stellar.useNextSequence(wallet.getAccountId(), true, Instant.now().minus(200, ChronoUnit.DAYS));
        stellar.node(0).keepsHistorySince(Instant.now().minus(90, ChronoUnit.DAYS));
        stellar.node(2).keepsHistorySince(Instant.now().minus(32, ChronoUnit.DAYS));

        watchdog.run();
        assertThat(orders.findByTenantIdAndId(TENANT, unpaid).orElseThrow().getChainVerdictAt()).isNull();
        assertThatThrownBy(() -> prepare(wallet)).hasMessage("PAYMENT_IN_PROGRESS");

        // Two are enough to close it. The first one will never tell, so the next payment waits for the closing to be final.
        stellar.node(2).keepsHistorySince(Instant.now().minus(300, ChronoUnit.DAYS));
        assertThatThrownBy(() -> prepare(wallet)).hasMessage("PAYMENT_IN_PROGRESS");
        assertThat(statusOf(unpaid)).isEqualTo(OrderStatus.EXPIRED);
        closedMinutesAgo("orders", unpaid, 24 * 60 + 1);
        assertThat(submit(prepare(wallet), wallet).status()).isEqualTo("COMPLETED");
        assertThat(stellar.paymentsBy(wallet.getAccountId())).isEqualTo(1);
    }

    @Test
    void lostPaymentOfThePast_isDeliveredWhenTheBuyerComesBack_insteadOfChargingAgain() {
        String paid = expiredByTheOldVersion(true, 3);

        assertThatThrownBy(() -> prepare(wallet)).hasMessage("Content already purchased");

        assertThat(statusOf(paid)).isEqualTo(OrderStatus.COMPLETED);
        assertThat(accesses()).isEqualTo(1);
    }

    @Test
    void buyerWhoPaidTwiceInThePast_keepsOneAccess_andBothPaymentsAreRecorded() {
        String lost = expiredByTheOldVersion(true, 3);
        Order second = orders.findByTenantIdAndId(TENANT, lost).orElseThrow();
        second.setId(null);
        second.setStatus(OrderStatus.COMPLETED);
        second.setStellarTxHash("cd".repeat(32));
        second.setCompletedAt(LocalDateTime.now(ZoneOffset.UTC).minusDays(2));
        payments.ensureEntitlement(orders.save(second));

        watchdog.run();

        assertThat(statusOf(lost)).isEqualTo(OrderStatus.COMPLETED);
        assertThat(accesses()).isEqualTo(1);
        // The right exists through the other payment: nothing to repair, no alert in every cycle.
        assertThat(watchdog.backfillMissingEntitlements()).isZero();
    }

    @Test
    void ordersThatWereNeverSubmitted_areNotLookedUp() {
        String abandoned = prepare(wallet).orderId();
        setOrder("orders", abandoned, new Document("status", "EXPIRED").append("expiresAt", minutesAgo(60)));

        watchdog.run();

        assertThat(stellar.node(0).lookups()).isZero();
    }

    // ── fairness and concurrency ────────────────────────────────

    @Test
    void manyOrdersWithoutAVerdict_doNotHoldBackARecentPayment() {
        // The old ones cannot be settled: their hash is not the one of their transaction.
        Order model = orders.findByTenantIdAndId(TENANT, orphanedInProcessing(false).orderId()).orElseThrow();
        for (int i = 0; i < 120; i++) {
            model.setId(null);
            model.setEntryId("old-" + i);
            model.setStellarTxHash(String.format("%064x", i + 1));
            model.setExpiresAt(LocalDateTime.now(ZoneOffset.UTC).minusDays(90));
            orders.save(model);
        }
        model.setId(null);
        model.setEntryId("recent");
        model.setStellarTxHash("ef".repeat(32));
        model.setExpiresAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5));
        String recent = orders.save(model).getId();
        stellar.recordPaidHash("ef".repeat(32), wallet.getAccountId());

        for (int cycle = 0; cycle < 3; cycle++) {
            watchdog.run();
        }

        assertThat(statusOf(recent)).isEqualTo(OrderStatus.COMPLETED);
        assertThat(template.count(Query.query(Criteria.where("status").is("PROCESSING")
                .and("nextReconcileAt").gt(LocalDateTime.now(ZoneOffset.UTC))), "orders")).isGreaterThanOrEqualTo(120);
    }

    @Test
    void aFloodOfRefusedOrders_doesNotHoldBackAPaymentThatWasSent() {
        String paid = orphanedInProcessing(true).orderId();
        setOrder("orders", paid, new Document("nextReconcileAt", minutesAgo(0)));
        Order refused = orders.findByTenantIdAndId(TENANT, paid).orElseThrow();
        refused.setStatus(OrderStatus.FAILED);
        refused.setNextReconcileAt(null);
        for (int i = 0; i < 60; i++) {
            refused.setId(null);
            refused.setEntryId("refused-" + i);
            refused.setStellarTxHash(String.format("%064x", i + 1));
            orders.save(refused);
        }

        watchdog.run();

        assertThat(statusOf(paid)).isEqualTo(OrderStatus.COMPLETED);
    }

    @Test
    void anUnreadableCompletedOrder_doesNotStopTheReconciliation() {
        String paid = orphanedInProcessing(true).orderId();
        template.getCollection("orders").insertOne(new Document("tenantId", TENANT).append("userId", "x")
                .append("status", "COMPLETED").append("targetType", "FROM_ANOTHER_VERSION")
                .append("stellarTxHash", "aa".repeat(32)).append("completedAt", new java.util.Date()));

        watchdog.run();

        assertThat(statusOf(paid)).isEqualTo(OrderStatus.COMPLETED);
    }

    @Test
    void theWordOfOneNode_neverClosesAPaidOrderWhileTheOthersAreDown() {
        String paid = orphanedInProcessing(true).orderId();
        stellar.node(0).hidesTransactions();
        stellar.node(1).answersEverythingWith(503, "{}");
        stellar.node(2).answersEverythingWith(503, "{}");

        watchdog.run();
        assertThat(statusOf(paid)).isEqualTo(OrderStatus.PROCESSING);

        stellar.everyNode(FakeStellarNetwork.Node::healthy);
        watchdog.run();
        assertThat(statusOf(paid)).isEqualTo(OrderStatus.COMPLETED);
    }

    /** The scans run every 30 s for good: none may walk a whole collection. */
    @Test
    void theScansOfTheWatchdog_useIndexes() {
        orphanedInProcessing(false);
        expiredByTheOldVersion(false, 3);
        template.getDb().runCommand(new Document("profile", 2));
        try {
            watchdog.run();
        } finally {
            template.getDb().runCommand(new Document("profile", 0));
        }
        List<String> plans = new ArrayList<>();
        template.getCollection("system.profile")
                .find(new Document("op", "query").append("command.sort.nextReconcileAt", 1))
                .forEach(d -> plans.add(d.getString("ns") + " " + d.getString("planSummary")));
        assertThat(plans).hasSize(5).noneMatch(plan -> plan.contains("COLLSCAN"));
    }

    @Test
    void severalInstancesAndTheBuyerAtOnce_completeItOnce() throws Exception {
        String orderId = orphanedInProcessing(true).orderId();
        try (ExecutorService pool = Executors.newFixedThreadPool(6)) {
            List<Future<?>> running = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                PaymentReconciliationWatchdog instance = newWatchdog();
                running.add(pool.submit(instance::run));
            }
            for (int i = 0; i < 2; i++) {
                running.add(pool.submit(() -> assertThatThrownBy(() -> prepare(wallet))
                        .hasMessage("Content already purchased")));
            }
            for (Future<?> f : running) {
                f.get();
            }
        }
        assertThat(statusOf(orderId)).isEqualTo(OrderStatus.COMPLETED);
        assertThat(accesses()).isEqualTo(1);
        assertThat(template.getCollection("orders").countDocuments()).isEqualTo(1);
    }

    // ── plan orders share the defect and the fix ────────────────

    private String planPaidButUnconfirmed() {
        PlanOrderService.PreparePlanResponse prepared =
                plans.prepare(TENANT, BUYER, "MONTHLY", wallet.getAccountId());
        stellar.everyNode(n -> n.answersLookupsWith(503, "{}"));
        assertThat(plans.submit(TENANT, BUYER, prepared.orderId(), sign(prepared.unsignedXdr(), wallet)).status())
                .isEqualTo("PROCESSING");
        return prepared.orderId();
    }

    private String planStatus(String orderId) {
        return planOrders.findById(orderId).orElseThrow().getStatus();
    }

    @Test
    void planPaymentThatCouldNotBeConfirmed_isCompletedByTheWatchdog_andApplied() {
        String orderId = planPaidButUnconfirmed();
        assertThatThrownBy(() -> plans.prepare(TENANT, BUYER, "MONTHLY", wallet.getAccountId()))
                .hasMessage("PAYMENT_IN_PROGRESS");
        verify(planApply, never()).apply(anyString());

        stellar.everyNode(FakeStellarNetwork.Node::healthy);
        watchdog.run();

        assertThat(planStatus(orderId)).isEqualTo("COMPLETED");
        verify(planApply, atLeastOnce()).apply(orderId);
        assertThat(stellar.paymentsBy(wallet.getAccountId())).isEqualTo(1);
    }

    @Test
    void refusedPlanPurchase_isWatched_andRetriedOnlyIfItCannotChargeTwice() {
        stellar.onSubmit(SubmitMode.REFUSE);
        PlanOrderService.PreparePlanResponse refused =
                plans.prepare(TENANT, BUYER, "MONTHLY", wallet.getAccountId());
        assertThatThrownBy(() -> plans.submit(TENANT, BUYER, refused.orderId(),
                sign(refused.unsignedXdr(), wallet))).hasMessageContaining("rejected");

        assertThatThrownBy(() -> plans.prepare(TENANT, BUYER, "MONTHLY", KeyPair.random().getAccountId()))
                .hasMessage("PAYMENT_IN_PROGRESS");
        stellar.onSubmit(SubmitMode.APPLY);
        PlanOrderService.PreparePlanResponse retry =
                plans.prepare(TENANT, BUYER, "MONTHLY", wallet.getAccountId());
        assertThat(plans.submit(TENANT, BUYER, retry.orderId(), sign(retry.unsignedXdr(), wallet)).status())
                .isEqualTo("COMPLETED");

        setOrder("plan_orders", refused.orderId(), new Document("expiresAt", minutesAgo(10)));
        watchdog.run();
        assertThat(planStatus(refused.orderId())).isEqualTo("EXPIRED");
        assertThat(stellar.paymentsBy(wallet.getAccountId())).isEqualTo(1);
    }

    /** The owner was told "did not complete", the payment completes behind, and they press Pay again. */
    @Test
    void planPaidAndCompletedBehindTheOwnersBack_isNotChargedAgain() {
        String orderId = planPaidButUnconfirmed();
        stellar.everyNode(FakeStellarNetwork.Node::healthy);
        watchdog.run();
        assertThat(planStatus(orderId)).isEqualTo("COMPLETED");

        assertThatThrownBy(() -> buyPlan(wallet)).hasMessage(PaymentService.PREVIOUS_PAYMENT_COMPLETED);
        assertThatThrownBy(() -> buyPlan(wallet)).hasMessage("PAYMENT_IN_PROGRESS");
        assertThat(stellar.paymentsBy(wallet.getAccountId())).isEqualTo(1);

        // A renewal is a new decision: it is only a matter of minutes.
        setOrder("plan_orders", orderId, new Document("completedAt", minutesAgo(16)));
        assertThat(buyPlan(wallet).status()).isEqualTo("COMPLETED");
    }

    /** What the panel last said was "wait and retry": however late they do, they are told before being charged. */
    @Test
    void planPaidAndCompletedBehindTheOwnersBack_isToldHoweverLateTheyRetry_andOnlyOnce() {
        String orderId = planPaidButUnconfirmed();
        stellar.everyNode(FakeStellarNetwork.Node::healthy);
        watchdog.run();
        setOrder("plan_orders", orderId, new Document("completedAt", minutesAgo(3 * 24 * 60)));

        assertThatThrownBy(() -> buyPlan(OTHER_WALLET)).hasMessage(PaymentService.PREVIOUS_PAYMENT_COMPLETED);
        assertThat(charged()).isEqualTo(1);

        PlanOrderService.PlanOrderStatusResponse renewal = buyPlan(OTHER_WALLET);
        assertThat(renewal.status()).isEqualTo("COMPLETED");

        // That one was answered as paid: at the next renewal there is nothing to tell.
        setOrder("plan_orders", renewal.orderId(), new Document("completedAt", minutesAgo(24 * 60 + 1)));
        assertThat(buyPlan(OTHER_WALLET).status()).isEqualTo("COMPLETED");
        assertThat(charged()).isEqualTo(3);
    }

    /** The panel stops waiting before a slow confirmation ends: it says that it failed, and the service completes it. */
    @Test
    void planPaidWhoseAnswerNeverArrived_isToldBeforeChargingAgain() {
        PlanOrderService.PlanOrderStatusResponse paid = buyPlan(wallet);
        assertThat(paid.status()).isEqualTo("COMPLETED");
        setOrder("plan_orders", paid.orderId(), new Document("completedAt", minutesAgo(23 * 60)));

        assertThatThrownBy(() -> buyPlan(OTHER_WALLET)).hasMessage(PaymentService.PREVIOUS_PAYMENT_COMPLETED);
        assertThat(charged()).isEqualTo(1);

        assertThat(buyPlan(OTHER_WALLET).status()).isEqualTo("COMPLETED");
    }

    @Test
    void planCompletedWhileTheOwnerPreparesAnother_isNotChargedAgain() {
        String orderId = planPaidButUnconfirmed();
        stellar.everyNode(FakeStellarNetwork.Node::healthy);
        beforeListingPlans = watchdog::run;

        assertThatThrownBy(() -> plans.prepare(TENANT, BUYER, "MONTHLY", wallet.getAccountId()))
                .hasMessage(PaymentService.PREVIOUS_PAYMENT_COMPLETED);
        assertThat(planStatus(orderId)).isEqualTo("COMPLETED");
        assertThat(planOrders.count()).isEqualTo(1);
    }

    @Test
    void planSubmittedWhileAnotherWalletReplacesIt_isNotChargedAgain() {
        PlanOrderService.PreparePlanResponse first =
                plans.prepare(TENANT, BUYER, "MONTHLY", wallet.getAccountId());
        afterListingPlans = () -> {
            stellar.everyNode(n -> n.answersLookupsWith(503, "{}"));
            plans.submit(TENANT, BUYER, first.orderId(), sign(first.unsignedXdr(), wallet));
        };

        assertThatThrownBy(() -> plans.prepare(TENANT, BUYER, "MONTHLY", KeyPair.random().getAccountId()))
                .hasMessage("PAYMENT_IN_PROGRESS");
        assertThat(planStatus(first.orderId())).isEqualTo("PROCESSING");
        assertThat(planOrders.count()).isEqualTo(1);
    }

    @Test
    void planPreparedAgainWithAnotherWallet_leavesOnlyOneOrderPayable() {
        PlanOrderService.PreparePlanResponse first =
                plans.prepare(TENANT, BUYER, "MONTHLY", wallet.getAccountId());
        KeyPair otherWallet = KeyPair.random();
        PlanOrderService.PreparePlanResponse second =
                plans.prepare(TENANT, BUYER, "MONTHLY", otherWallet.getAccountId());

        assertThatThrownBy(() -> plans.submit(TENANT, BUYER, first.orderId(), sign(first.unsignedXdr(), wallet)))
                .isInstanceOf(RuntimeException.class);
        assertThat(plans.submit(TENANT, BUYER, second.orderId(), sign(second.unsignedXdr(), otherWallet)).status())
                .isEqualTo("COMPLETED");
        assertThat(stellar.paymentsBy(wallet.getAccountId())).isZero();
        assertThat(stellar.paymentsBy(otherWallet.getAccountId())).isEqualTo(1);
    }

    // ── tips and publishing payments: same doubt, same protection ─

    private PreparePaymentResponse fastPass(KeyPair from) {
        Space space = mock(Space.class);
        when(space.effectiveFastPassPriceUsd()).thenReturn(new BigDecimal("2"));
        when(publishingQueue.requireFastPassTarget(any(), any(), any(), any(), any())).thenReturn(space);
        return payments.prepareFastPass(TENANT, BUYER,
                new PrepareFastPassRequest("space-1", "ENTRY", "entry-9", from.getAccountId()));
    }

    private PreparePaymentResponse publishFee(KeyPair from) {
        PublishingQueueItem item = new PublishingQueueItem();
        item.setId("item-1");
        item.setSpaceId("space-1");
        item.setEntityType(PublishingEntityType.ENTRY);
        item.setEntityId("entry-9");
        when(publishingQueue.requireBoostableItem(any(), any(), any())).thenReturn(item);
        return payments.preparePublishFee(TENANT, BUYER,
                new PreparePublishFeeRequest("item-1", from.getAccountId(), new BigDecimal("3")));
    }

    private PreparePaymentResponse tip(KeyPair from) {
        return payments.prepareTip(TENANT, BUYER,
                new PrepareTipRequest("entry-1", null, null, from.getAccountId(), new BigDecimal("1.00")));
    }

    static Stream<Arguments> repeatablePayments() {
        return Stream.of(
                repeatable("FastPass", UnsettledPaymentsIntegrationTest::fastPass),
                repeatable("publishing fee", UnsettledPaymentsIntegrationTest::publishFee),
                repeatable("tip", UnsettledPaymentsIntegrationTest::tip));
    }

    private static Arguments repeatable(
            String name, BiFunction<UnsettledPaymentsIntegrationTest, KeyPair, PreparePaymentResponse> prepare) {
        return Arguments.of(Named.of(name, prepare));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("repeatablePayments")
    void repeatablePayment_isNotChargedAgainWhileTheFirstIsInDoubt(
            BiFunction<UnsettledPaymentsIntegrationTest, KeyPair, PreparePaymentResponse> prepare) {
        PreparePaymentResponse first = prepare.apply(this, wallet);
        payments.lockAndVerify(TENANT, BUYER,
                new SubmitPaymentRequest(first.orderId(), sign(first.unsignedXdr(), wallet)));
        stellar.recordPaid(first.unsignedXdr());
        stellar.everyNode(n -> n.answersLookupsWith(503, "{}"));

        assertThatThrownBy(() -> prepare.apply(this, wallet)).hasMessage("PAYMENT_IN_PROGRESS");

        // The attempt that finds it paid completes it and says so; from then on a new one is a new decision.
        stellar.everyNode(FakeStellarNetwork.Node::healthy);
        assertThatThrownBy(() -> prepare.apply(this, wallet)).hasMessage(PaymentService.PREVIOUS_PAYMENT_COMPLETED);
        assertThat(statusOf(first.orderId())).isEqualTo(OrderStatus.COMPLETED);
        assertThat(prepare.apply(this, wallet).orderId()).isNotEqualTo(first.orderId());
        assertThat(stellar.paymentsBy(wallet.getAccountId())).isEqualTo(1);
    }

    /** The first one was signed, and its submission is slow to arrive: the buyer starts again from another wallet. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("repeatablePayments")
    void repeatablePayment_preparedAgain_leavesOnlyTheLastOnePayable(
            BiFunction<UnsettledPaymentsIntegrationTest, KeyPair, PreparePaymentResponse> prepare) {
        KeyPair otherWallet = KeyPair.random();
        PreparePaymentResponse first = prepare.apply(this, wallet);
        PreparePaymentResponse second = prepare.apply(this, otherWallet);

        assertThatThrownBy(() -> submit(first, wallet)).isInstanceOf(RuntimeException.class);
        assertThat(submit(second, otherWallet).status()).isEqualTo("COMPLETED");
        assertThat(stellar.paymentsBy(wallet.getAccountId())).isZero();
    }

    /** Paid and in the ledger, but the server never got to confirm it. */
    private String paidInDoubt(BiFunction<UnsettledPaymentsIntegrationTest, KeyPair, PreparePaymentResponse> prepare) {
        PreparePaymentResponse first = prepare.apply(this, wallet);
        payments.lockAndVerify(TENANT, BUYER,
                new SubmitPaymentRequest(first.orderId(), sign(first.unsignedXdr(), wallet)));
        stellar.recordPaid(first.unsignedXdr());
        setOrder("orders", first.orderId(), new Document("expiresAt", minutesAgo(10)));
        return first.orderId();
    }

    /** NB-01: the web stopped waiting, the payment completed behind, and they press Pay again. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("repeatablePayments")
    void repeatablePayment_completedBehindTheBuyersBack_isToldBeforeChargingAgain(
            BiFunction<UnsettledPaymentsIntegrationTest, KeyPair, PreparePaymentResponse> prepare) {
        String first = paidInDoubt(prepare);
        watchdog.run();
        assertThat(statusOf(first)).isEqualTo(OrderStatus.COMPLETED);

        assertThatThrownBy(() -> prepare.apply(this, wallet)).hasMessage(PaymentService.PREVIOUS_PAYMENT_COMPLETED);
        assertThat(template.getCollection("orders").countDocuments()).isEqualTo(1);

        // Told once: whoever insists wants another one.
        assertThat(prepare.apply(this, wallet).orderId()).isNotEqualTo(first);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("repeatablePayments")
    void repeatablePayment_whoseOutcomeTheBuyerSaw_isRepeatedFreely(
            BiFunction<UnsettledPaymentsIntegrationTest, KeyPair, PreparePaymentResponse> prepare) {
        String first = paidInDoubt(prepare);
        watchdog.run();
        assertThat(payments.getOrderStatus(TENANT, BUYER, first).status()).isEqualTo("COMPLETED");

        assertThat(prepare.apply(this, wallet).orderId()).isNotEqualTo(first);
    }

    @Test
    void aWindowLeftWaitingBehind_doesNotCountAsHavingToldTheBuyerWhoIsTryingAgain() {
        String first = paidInDoubt(UnsettledPaymentsIntegrationTest::tip);
        stellar.everyNode(n -> n.answersLookupsWith(503, "{}"));
        assertThatThrownBy(() -> tip(wallet)).hasMessage("PAYMENT_IN_PROGRESS");
        stellar.everyNode(FakeStellarNetwork.Node::healthy);
        watchdog.run();
        assertThat(payments.getOrderStatus(TENANT, BUYER, first).status()).isEqualTo("COMPLETED");

        assertThatThrownBy(() -> tip(wallet)).hasMessage(PaymentService.PREVIOUS_PAYMENT_COMPLETED);
    }

    @Test
    void severalUnseenTips_areToldAtOnce() {
        String first = paidInDoubt(UnsettledPaymentsIntegrationTest::tip);
        watchdog.run();
        Order second = orders.findByTenantIdAndId(TENANT, first).orElseThrow();
        second.setId(null);
        second.setStellarTxHash("ef".repeat(32));
        orders.save(second);

        assertThatThrownBy(() -> tip(wallet)).hasMessage(PaymentService.PREVIOUS_PAYMENT_COMPLETED);
        assertThat(tip(wallet).orderId()).isNotNull();
    }

    @Test
    void anUnseenTip_holdsBackOnlyTheSameTarget_andOnlyForADay() {
        String first = paidInDoubt(UnsettledPaymentsIntegrationTest::tip);
        watchdog.run();

        assertThat(payments.prepareTip(TENANT, BUYER, new PrepareTipRequest(
                "entry-2", null, null, wallet.getAccountId(), new BigDecimal("1.00"))).orderId()).isNotNull();
        setOrder("orders", first, new Document("completedAt", minutesAgo(24 * 60 + 1)));
        assertThat(tip(wallet).orderId()).isNotEqualTo(first);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("repeatablePayments")
    void repeatablePayment_refusedByTheNetwork_isRetriedOnlyIfItCannotChargeTwice(
            BiFunction<UnsettledPaymentsIntegrationTest, KeyPair, PreparePaymentResponse> prepare) {
        stellar.onSubmit(SubmitMode.REFUSE);
        PreparePaymentResponse refused = prepare.apply(this, wallet);
        assertThatThrownBy(() -> submit(refused, wallet)).hasMessageContaining("rejected");

        assertThatThrownBy(() -> prepare.apply(this, KeyPair.random())).hasMessage("PAYMENT_IN_PROGRESS");
        stellar.onSubmit(SubmitMode.APPLY);
        assertThat(submit(prepare.apply(this, wallet), wallet).status()).isEqualTo("COMPLETED");
        assertThat(stellar.paymentsBy(wallet.getAccountId())).isEqualTo(1);
    }

    @Test
    void lostPlanPaymentOfThePast_isFoundAndApplied() {
        String orderId = planPaidButUnconfirmed();
        setOrder("plan_orders", orderId, new Document("status", "EXPIRED").append("expiresAt", minutesAgo(60 * 24)));
        stellar.everyNode(FakeStellarNetwork.Node::healthy);

        watchdog.run();

        assertThat(planStatus(orderId)).isEqualTo("COMPLETED");
        verify(planApply).apply(orderId);
    }
}
