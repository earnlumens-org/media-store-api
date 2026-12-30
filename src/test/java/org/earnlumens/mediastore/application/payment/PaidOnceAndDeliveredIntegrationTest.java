package org.earnlumens.mediastore.application.payment;

import com.mongodb.client.MongoClient;
import org.bson.Document;
import org.earnlumens.mediastore.application.plan.PlanOrderService;
import org.earnlumens.mediastore.application.publishing.EntrySpacePublicationAdapter;
import org.earnlumens.mediastore.application.publishing.PublishingBlockScheduler;
import org.earnlumens.mediastore.application.publishing.PublishingQueueService;
import org.earnlumens.mediastore.application.space.SpaceValidationService;
import org.earnlumens.mediastore.domain.media.dto.request.PrepareFastPassRequest;
import org.earnlumens.mediastore.domain.media.dto.request.PreparePaymentRequest;
import org.earnlumens.mediastore.domain.media.dto.request.PreparePublishFeeRequest;
import org.earnlumens.mediastore.domain.media.dto.request.SubmitPaymentRequest;
import org.earnlumens.mediastore.domain.media.dto.response.PreparePaymentResponse;
import org.earnlumens.mediastore.domain.media.dto.response.SubmitPaymentResponse;
import org.earnlumens.mediastore.domain.media.model.Collection;
import org.earnlumens.mediastore.domain.media.model.CollectionStatus;
import org.earnlumens.mediastore.domain.media.model.Entry;
import org.earnlumens.mediastore.domain.media.model.EntryStatus;
import org.earnlumens.mediastore.domain.media.model.ModerationBlock;
import org.earnlumens.mediastore.domain.media.model.Order;
import org.earnlumens.mediastore.domain.media.model.PaymentSplit;
import org.earnlumens.mediastore.domain.media.model.SplitRole;
import org.earnlumens.mediastore.domain.media.model.TargetType;
import org.earnlumens.mediastore.domain.media.repository.CollectionRepository;
import org.earnlumens.mediastore.domain.publishing.model.PublishingBlock;
import org.earnlumens.mediastore.domain.publishing.model.PublishingBlockStatus;
import org.earnlumens.mediastore.domain.publishing.model.PublishingEntityType;
import org.earnlumens.mediastore.domain.publishing.model.PublishingQueueItem;
import org.earnlumens.mediastore.domain.publishing.model.PublishingQueueItemStatus;
import org.earnlumens.mediastore.domain.space.Space;
import org.earnlumens.mediastore.domain.space.repository.SpaceRepository;
import org.earnlumens.mediastore.infrastructure.billing.read.PlatformBillingConfigReadRepository;
import org.earnlumens.mediastore.infrastructure.config.CompletedTxHashIndexMigration;
import org.earnlumens.mediastore.infrastructure.config.CoreIndexMigration;
import org.earnlumens.mediastore.infrastructure.config.PlanOrderIndexMigration;
import org.earnlumens.mediastore.infrastructure.config.PlatformConfig;
import org.earnlumens.mediastore.infrastructure.config.PublishingIndexMigration;
import org.earnlumens.mediastore.infrastructure.config.StellarConfig;
import org.earnlumens.mediastore.infrastructure.external.admin.PlanApplyClient;
import org.earnlumens.mediastore.infrastructure.external.pricing.PriceSnapshot;
import org.earnlumens.mediastore.infrastructure.external.pricing.PriceUpdateMode;
import org.earnlumens.mediastore.infrastructure.external.pricing.XlmUsdPriceService;
import org.earnlumens.mediastore.infrastructure.lock.DistributedLockService;
import org.earnlumens.mediastore.infrastructure.persistence.media.adapter.EntitlementRepositoryImpl;
import org.earnlumens.mediastore.infrastructure.persistence.media.adapter.EntryRepositoryImpl;
import org.earnlumens.mediastore.infrastructure.persistence.media.adapter.OrderRepositoryImpl;
import org.earnlumens.mediastore.infrastructure.persistence.media.mapper.EntitlementMapperImpl;
import org.earnlumens.mediastore.infrastructure.persistence.media.mapper.EntryMapperImpl;
import org.earnlumens.mediastore.infrastructure.persistence.media.mapper.OrderMapperImpl;
import org.earnlumens.mediastore.infrastructure.persistence.media.repository.EntitlementMongoRepository;
import org.earnlumens.mediastore.infrastructure.persistence.media.repository.EntryMongoRepository;
import org.earnlumens.mediastore.infrastructure.persistence.media.repository.EntryMongoRepositoryCustomImpl;
import org.earnlumens.mediastore.infrastructure.persistence.media.repository.OrderMongoRepository;
import org.earnlumens.mediastore.infrastructure.persistence.payment.CompletedOrderClosing;
import org.earnlumens.mediastore.infrastructure.persistence.plan.PlanOrderMongoRepository;
import org.earnlumens.mediastore.infrastructure.persistence.publishing.adapter.PublishingBlockRepositoryImpl;
import org.earnlumens.mediastore.infrastructure.persistence.publishing.adapter.PublishingQueueItemRepositoryImpl;
import org.earnlumens.mediastore.infrastructure.persistence.publishing.mapper.PublishingBlockMapper;
import org.earnlumens.mediastore.infrastructure.persistence.publishing.mapper.PublishingQueueItemMapper;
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
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;
import org.springframework.data.domain.PageRequest;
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
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * The economic principle of EarnLumens, end to end against a real {@code mongod}
 * and the real Stellar SDK: a buyer is charged once and only for what can be
 * delivered, and what they paid for reaches them without anybody asking for it.
 */
class PaidOnceAndDeliveredIntegrationTest {

    private static final String TENANT = "earnlumens";
    private static final String BUYER = "buyer-1";
    private static final String SPACE = "space-1";
    private static final String SELLER_WALLET = KeyPair.random().getAccountId();
    private static final Network NETWORK = new Network(FakeStellarNetwork.PASSPHRASE);

    private static EmbeddedMongoReplicaSet mongo;
    private static MongoClient client;
    private static MongoTemplate template;

    private final KeyPair wallet = KeyPair.random();
    private final KeyPair otherWallet = KeyPair.random();
    private final Collection collection = new Collection();
    private FakeStellarNetwork stellar;
    private OrderRepositoryImpl orders;
    private EntryRepositoryImpl entries;
    private PublishingQueueService queue;
    private PublishingBlockScheduler scheduler;
    private PublishingBlockRepositoryImpl blocks;
    private PublishingQueueItemRepositoryImpl items;
    private PaymentService payments;
    private PlanOrderService plans;
    private PaymentReconciliationWatchdog watchdog;

    @BeforeAll
    static void startMongod() {
        mongo = EmbeddedMongoReplicaSet.start();
        client = mongo.newClient();
        template = new MongoTemplate(client, "delivery_" + UUID.randomUUID().toString().replace("-", ""));
        new CoreIndexMigration(template).run(null);
        new PlanOrderIndexMigration(template).run(null);
        new CompletedTxHashIndexMigration(template).run(null);
        new PublishingIndexMigration(template).run(null);
    }

    @AfterAll
    static void stopMongod() {
        if (client != null) client.close();
        if (mongo != null) mongo.close();
    }

    @BeforeEach
    void setUp() {
        for (String name : List.of("orders", "plan_orders", "entitlements", "entries", "publishing_blocks",
                "publishing_queue_items")) {
            template.getCollection(name).deleteMany(new Document());
        }
        stellar = new FakeStellarNetwork(3);
        CompletedOrderClosing closing = new CompletedOrderClosing(template, 0);
        MongoRepositoryFactory factory = new MongoRepositoryFactory(template);
        orders = new OrderRepositoryImpl(factory.getRepository(OrderMongoRepository.class),
                new OrderMapperImpl(), template, closing);
        EntitlementRepositoryImpl entitlements = new EntitlementRepositoryImpl(
                factory.getRepository(EntitlementMongoRepository.class), new EntitlementMapperImpl(), template);
        entries = new EntryRepositoryImpl(factory.getRepository(EntryMongoRepository.class,
                new EntryMongoRepositoryCustomImpl(template)), new EntryMapperImpl(), template);
        blocks = spy(new PublishingBlockRepositoryImpl(template, new PublishingBlockMapper()));
        items = spy(new PublishingQueueItemRepositoryImpl(template, new PublishingQueueItemMapper()));

        collection.setId("collection-1");
        collection.setTenantId(TENANT);
        collection.setUserId("seller-1");
        collection.setPaid(true);
        collection.setStatus(CollectionStatus.PUBLISHED);
        collection.setPriceXlm(new BigDecimal("5"));
        collection.setPaymentSplits(toSeller());
        CollectionRepository collections = mock(CollectionRepository.class);
        when(collections.findByTenantIdAndId(TENANT, "collection-1")).thenReturn(Optional.of(collection));

        Space space = new Space();
        space.setId(SPACE);
        space.setTenantId(TENANT);
        space.setPublishingBlockSize(2);
        space.setPublishingBlockIntervalMinutes(10);
        SpaceRepository spaces = mock(SpaceRepository.class);
        when(spaces.findByTenantIdAndId(TENANT, SPACE)).thenReturn(Optional.of(space));
        when(spaces.findByTenantIdAndIdIn(any(), any())).thenReturn(List.of(space));
        SpaceValidationService validation = mock(SpaceValidationService.class);
        when(validation.validateForPublish(any(), any(), any())).thenAnswer(inv -> inv.getArgument(2));
        queue = spy(new PublishingQueueService(blocks, items, spaces, validation,
                List.of(new EntrySpacePublicationAdapter(entries))));
        DistributedLockService lock = mock(DistributedLockService.class);
        when(lock.tryAcquire(anyString(), any())).thenReturn(true);
        scheduler = new PublishingBlockScheduler(blocks, items, queue, lock);

        StellarConfig config = new StellarConfig();
        config.setNetworkPassphrase(FakeStellarNetwork.PASSPHRASE);
        StellarTransactionService stellarService =
                new StellarTransactionService(config, new HorizonServerPool(stellar.urls(), Server::new));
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
        platform.setWallet(KeyPair.random().getAccountId());
        platform.setFeePercent(new BigDecimal("10.00"));
        PlatformBillingConfigReadRepository billing = mock(PlatformBillingConfigReadRepository.class);
        when(billing.findById(any())).thenReturn(Optional.empty());

        payments = new PaymentService(entries, collections, orders, entitlements, stellarService, config,
                platform, prices, tenants, null, null, queue);
        plans = new PlanOrderService(factory.getRepository(PlanOrderMongoRepository.class), template, tenants, billing,
                stellarService, config, platform, prices, mock(PlanApplyClient.class), closing);
        watchdog = new PaymentReconciliationWatchdog(orders, entitlements, payments, plans, lock, true, 24);

        save("content", "seller-1");
    }

    @AfterEach
    void tearDown() {
        stellar.close();
    }

    // ── fixtures ────────────────────────────────────────────────

    private static List<PaymentSplit> toSeller() {
        return List.of(new PaymentSplit(SELLER_WALLET, SplitRole.SELLER, new BigDecimal("100.00")));
    }

    private Entry save(String id, String owner) {
        Entry entry = new Entry();
        entry.setId(id);
        entry.setTenantId(TENANT);
        entry.setUserId(owner);
        entry.setPaid(true);
        entry.setStatus(EntryStatus.PUBLISHED);
        entry.setPriceXlm(new BigDecimal("5"));
        entry.setPaymentSplits(toSeller());
        return entries.save(entry);
    }

    private PreparePaymentResponse purchase(KeyPair from) {
        return payments.prepare(TENANT, BUYER, new PreparePaymentRequest("content", null, null, null, from.getAccountId()));
    }

    private PreparePaymentResponse purchaseOfCollection(KeyPair from) {
        return payments.prepare(TENANT, BUYER,
                new PreparePaymentRequest(null, "collection-1", null, null, from.getAccountId()));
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

    private static void set(String collection, String id, String field, Object value) {
        assertThat(template.updateFirst(Query.query(Criteria.where("_id").is(id)), new Update().set(field, value),
                collection).getMatchedCount()).isEqualTo(1);
    }

    private static Document order(String id) {
        return template.findById(id, Document.class, "orders");
    }

    private static long accesses() {
        return template.getCollection("entitlements").countDocuments(new Document("status", "ACTIVE"));
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
    }

    /** What two prepares that did not see each other leave behind: two orders for the same thing, both payable. */
    private List<PreparePaymentResponse> preparedAtTheSameTime(
            Function<KeyPair, PreparePaymentResponse> prepare, KeyPair first, KeyPair second) {
        PreparePaymentResponse a = prepare.apply(first);
        set("orders", a.orderId(), "userId", "somebody-else");
        PreparePaymentResponse b = prepare.apply(second);
        set("orders", a.orderId(), "userId", BUYER);
        assertThat(b.orderId()).isNotEqualTo(a.orderId());
        return List.of(a, b);
    }

    /** The real call, with something else happening right before it returns to whoever made it: once. */
    private static Answer<Object> meanwhile(Runnable somethingElse) {
        AtomicBoolean pending = new AtomicBoolean(true);
        return call -> {
            Object result = call.callRealMethod();
            if (pending.getAndSet(false)) {
                somethingElse.run();
            }
            return result;
        };
    }

    private void assertRefusedWithoutCharging(PreparePaymentResponse prepared, KeyPair signer, String reason) {
        assertThatThrownBy(() -> submit(prepared, signer)).hasMessage(reason);
        assertThat(stellar.paymentsBy(signer.getAccountId())).isZero();
        assertThat(order(prepared.orderId()).getString("status")).isEqualTo("FAILED");
    }

    // ── nobody pays for what cannot be delivered ────────────────

    @ParameterizedTest
    @ValueSource(strings = {"withdrawn", "blocked by moderation", "deleted"})
    void contentThatStoppedBeingOnSaleBeforeTheSignature_isNotCharged(String what) {
        PreparePaymentResponse prepared = purchase(wallet);
        switch (what) {
            case "withdrawn" -> set("entries", "content", "status", "ARCHIVED");
            case "blocked by moderation" -> set("entries", "content", "moderationBlock", new Document("caseId", "case-1"));
            default -> template.remove(Query.query(Criteria.where("_id").is("content")), "entries");
        }

        assertRefusedWithoutCharging(prepared, wallet,
                what.equals("deleted") ? "Entry not found" : "Entry is not published");
        assertThatThrownBy(() -> purchase(wallet)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void collectionBlockedBeforeTheSignature_isNotCharged() {
        PreparePaymentResponse prepared = purchaseOfCollection(wallet);
        collection.setModerationBlock(new ModerationBlock());

        assertRefusedWithoutCharging(prepared, wallet, "Collection is not published");
        assertThatThrownBy(() -> purchaseOfCollection(wallet)).hasMessage("Collection is not published");
    }

    // ── nobody pays twice for the same thing ────────────────────

    static Stream<Arguments> oncePurchases() {
        return Stream.of(
                once("entry", PaidOnceAndDeliveredIntegrationTest::purchase),
                once("collection", PaidOnceAndDeliveredIntegrationTest::purchaseOfCollection));
    }

    private static Arguments once(String name,
                                  BiFunction<PaidOnceAndDeliveredIntegrationTest, KeyPair, PreparePaymentResponse> prepare) {
        return Arguments.of(Named.of(name, prepare));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("oncePurchases")
    void twoOrdersForTheSameContent_paidFromTwoWallets_chargeOnlyOne(
            BiFunction<PaidOnceAndDeliveredIntegrationTest, KeyPair, PreparePaymentResponse> prepare) {
        List<PreparePaymentResponse> both = preparedAtTheSameTime(from -> prepare.apply(this, from), wallet, otherWallet);

        assertThat(submit(both.get(0), wallet).status()).isEqualTo("COMPLETED");
        // Completing one expires the others of the buyer; a prepare that had not saved its order yet escapes that.
        set("orders", both.get(1).orderId(), "status", "PENDING");

        assertRefusedWithoutCharging(both.get(1), otherWallet, "Content already purchased");
        assertThat(accesses()).isEqualTo(1);
    }

    @Test
    void secondOrder_isNotChargedWhileTheFirstIsInDoubt() {
        List<PreparePaymentResponse> both = preparedAtTheSameTime(this::purchase, wallet, otherWallet);
        payments.lockAndVerify(TENANT, BUYER,
                new SubmitPaymentRequest(both.get(0).orderId(), sign(both.get(0).unsignedXdr(), wallet)));

        assertRefusedWithoutCharging(both.get(1), otherWallet, PaymentService.PAYMENT_IN_PROGRESS);
    }

    @Test
    void secondOrder_isNotChargedWhileOneTheNetworkRefusedCouldStillBeApplied() {
        List<PreparePaymentResponse> both = preparedAtTheSameTime(this::purchase, wallet, otherWallet);
        stellar.onSubmit(SubmitMode.REFUSE);
        assertThatThrownBy(() -> submit(both.get(0), wallet)).hasMessageContaining("rejected");
        stellar.onSubmit(SubmitMode.APPLY);

        assertRefusedWithoutCharging(both.get(1), otherWallet, PaymentService.PAYMENT_IN_PROGRESS);
    }

    @Test
    void secondOrder_fromTheSameWallet_isLetThrough_becauseTheNetworkChargesOnlyOne() {
        List<PreparePaymentResponse> both = preparedAtTheSameTime(this::purchase, wallet, wallet);
        stellar.onSubmit(SubmitMode.REFUSE);
        assertThatThrownBy(() -> submit(both.get(0), wallet)).hasMessageContaining("rejected");
        stellar.onSubmit(SubmitMode.APPLY);

        assertThat(submit(both.get(1), wallet).status()).isEqualTo("COMPLETED");
        assertThat(stellar.paymentsBy(wallet.getAccountId())).isEqualTo(1);
    }

    @RepeatedTest(15)
    void twoOrdersSubmittedAtTheSameInstant_neverChargeBoth() throws Exception {
        List<PreparePaymentResponse> both = preparedAtTheSameTime(this::purchase, wallet, otherWallet);
        CyclicBarrier start = new CyclicBarrier(2);
        try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
            List<Future<?>> submissions = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                PreparePaymentResponse prepared = both.get(i);
                KeyPair signer = i == 0 ? wallet : otherWallet;
                submissions.add(threads.submit(() -> {
                    start.await();
                    return submit(prepared, signer);
                }));
            }
            for (Future<?> submission : submissions) {
                try {
                    submission.get();
                } catch (ExecutionException refused) {
                    assertThat(refused.getCause()).isInstanceOf(IllegalStateException.class);
                }
            }
        }
        long charged = stellar.paymentsBy(wallet.getAccountId()) + stellar.paymentsBy(otherWallet.getAccountId());
        assertThat(charged).isLessThanOrEqualTo(1);
        assertThat(accesses()).isEqualTo(charged);
    }

    @ParameterizedTest(name = "first one in doubt: {0}")
    @ValueSource(booleans = {true, false})
    void twoPlanOrdersPreparedAtTheSameTime_chargeOnlyOne(boolean inDoubt) {
        var first = plans.prepare(TENANT, BUYER, "MONTHLY", wallet.getAccountId());
        set("plan_orders", first.orderId(), "ownerOauthUserId", "somebody-else");
        var second = plans.prepare(TENANT, BUYER, "MONTHLY", otherWallet.getAccountId());
        set("plan_orders", first.orderId(), "ownerOauthUserId", BUYER);
        if (inDoubt) {
            set("plan_orders", first.orderId(), "status", "PROCESSING");
            set("plan_orders", first.orderId(), "signedXdr", sign(first.unsignedXdr(), wallet));
        } else {
            plans.submit(TENANT, BUYER, first.orderId(), sign(first.unsignedXdr(), wallet));
        }

        assertThatThrownBy(() -> plans.submit(TENANT, BUYER, second.orderId(), sign(second.unsignedXdr(), otherWallet)))
                .hasMessage(PaymentService.PAYMENT_IN_PROGRESS);
        assertThat(stellar.paymentsBy(otherWallet.getAccountId())).isZero();
    }

    // ── publishing payments: a FastPass ─────────────────────────

    /** The next block of the space with its free places taken, which is when a FastPass is sold. */
    private PublishingBlock nextBlockFull() {
        for (int i = 1; i <= 2; i++) {
            save("free-" + i, "author-" + i);
            queue.enqueue(TENANT, "author-" + i, PublishingEntityType.ENTRY, "free-" + i, List.of(SPACE));
        }
        save("mine", BUYER);
        return blocks.findEarliestOpenBlock(TENANT, SPACE).orElseThrow();
    }

    private PreparePaymentResponse fastPass(KeyPair from) {
        return payments.prepareFastPass(TENANT, BUYER,
                new PrepareFastPassRequest(SPACE, "ENTRY", "mine", from.getAccountId()));
    }

    private List<PublishingQueueItem> placesOfMine() {
        return items.findByEntity(TENANT, PublishingEntityType.ENTRY, "mine");
    }

    private void assertMineHasItsFastPassIn(PublishingBlock block) {
        assertThat(placesOfMine()).filteredOn(PublishingQueueItem::isActive).singleElement().satisfies(item -> {
            assertThat(item.isFastPass()).isTrue();
            assertThat(item.getBlockId()).isEqualTo(block.getId());
        });
    }

    @Test
    void fastPassWhoseDeliveryFailed_isDeliveredWithoutAnybodyAsking_andOnlyOnce() {
        PublishingBlock next = nextBlockFull();
        PreparePaymentResponse prepared = fastPass(wallet);
        doThrow(new RuntimeException("Mongo down")).doThrow(new RuntimeException("Mongo down"))
                .doCallRealMethod().when(queue).applyPaymentEffect(any());

        assertThat(submit(prepared, wallet).status()).isEqualTo("COMPLETED");
        assertThat(placesOfMine()).isEmpty();
        watchdog.run();
        assertThat(placesOfMine()).isEmpty();

        watchdog.run();
        assertMineHasItsFastPassIn(next);
        watchdog.run();
        assertThat(placesOfMine()).hasSize(1);
        assertThat(blocks.findByTenantIdAndId(TENANT, next.getId()).orElseThrow().getFastPassSlots()).isEqualTo(1);
    }

    @Test
    void fastPassDeliveredButNotRecordedAsSuch_isNotDeliveredAgain_evenIfTheAuthorWithdrewTheEntry() {
        nextBlockFull();
        PreparePaymentResponse prepared = fastPass(wallet);
        submit(prepared, wallet);
        PublishingQueueItem item = placesOfMine().getFirst();
        queue.cancel(TENANT, BUYER, item.getId());

        // As this version leaves it and, without its order, as earlier ones did: with nothing, or with a later fee.
        for (List<String> recorded : List.of(List.of(prepared.orderId()), List.<String>of(), List.of("a-later-fee"))) {
            set("publishing_queue_items", item.getId(), "appliedOrderIds", recorded);
            template.updateFirst(Query.query(Criteria.where("_id").is(prepared.orderId())),
                    new Update().unset("deliveredAt"), "orders");
            watchdog.run();
            assertThat(placesOfMine()).hasSize(1);
            assertThat(order(prepared.orderId()).get("deliveredAt")).isNotNull();
        }
    }

    @Test
    void entryQueuedForFreeBeforeTheSignature_isNotChargedForAFastPass() {
        nextBlockFull();
        PreparePaymentResponse prepared = fastPass(wallet);
        queue.enqueue(TENANT, BUYER, PublishingEntityType.ENTRY, "mine", List.of(SPACE));

        assertRefusedWithoutCharging(prepared, wallet, "ALREADY_QUEUED");
    }

    @Test
    void entryQueuedForFreeWhileItsFastPassIsBeingConfirmed_takesThePlaceItPaidFor() {
        PublishingBlock next = nextBlockFull();
        PreparePaymentResponse prepared = fastPassPaidInDoubt();
        PublishingQueueItem free = queuedForFree();
        assertThat(free.getBlockId()).isNotEqualTo(next.getId());

        confirmLate(prepared);

        assertMineHasItsFastPassIn(next);
        assertThat(blocks.findByTenantIdAndId(TENANT, free.getBlockId()).orElseThrow().getBaseSlotsUsed()).isZero();
    }

    /** Paid and in the ledger, with the server unable to confirm it. */
    private PreparePaymentResponse fastPassPaidInDoubt() {
        return paidInDoubt(fastPass(wallet));
    }

    private PublishingQueueItem queuedForFree() {
        queue.enqueue(TENANT, BUYER, PublishingEntityType.ENTRY, "mine", List.of(SPACE));
        return placesOfMine().getFirst();
    }

    @Test
    void feePaidOnTheFreePlace_isKeptWhenTheFastPassMovesTheEntryForward() {
        PublishingBlock next = nextBlockFull();
        PreparePaymentResponse prepared = fastPassPaidInDoubt();
        PublishingQueueItem free = queuedForFree();
        PreparePaymentResponse seenFee = fee(free);
        submit(seenFee, wallet);
        assertThat(payments.getOrderStatus(TENANT, BUYER, seenFee.orderId()).status()).isEqualTo("COMPLETED");
        PreparePaymentResponse lateFee = feePaidInDoubt(free);

        confirmLate(prepared);
        confirmLate(lateFee);

        assertMineHasItsFastPassIn(next);
        assertThat(placesOfMine()).filteredOn(PublishingQueueItem::isActive).singleElement()
                .satisfies(item -> assertThat(item.getPriorityFeeXlm()).isEqualByComparingTo("6"));
    }

    @Test
    void entryWhoseFreePlaceIsCancelledWhileItsFastPassTakesIt_isPlacedAllTheSame() {
        PublishingBlock next = nextBlockFull();
        PreparePaymentResponse prepared = fastPassPaidInDoubt();
        PublishingQueueItem free = queuedForFree();
        doAnswer(meanwhile(() -> queue.cancel(TENANT, BUYER, free.getId())))
                .when(blocks).findEarliestOpenBlock(TENANT, SPACE);

        confirmLate(prepared);
        watchdog.run();

        assertMineHasItsFastPassIn(next);
        assertThat(blocks.findByTenantIdAndId(TENANT, next.getId()).orElseThrow().getFastPassSlots()).isEqualTo(1);
        assertThat(blocks.findByTenantIdAndId(TENANT, free.getBlockId()).orElseThrow().getBaseSlotsUsed()).isZero();
    }

    @Test
    void cancellingAnEntryThatItsFastPassHasJustMoved_freesThePlaceItReallyHad() {
        PublishingBlock next = nextBlockFull();
        PreparePaymentResponse prepared = fastPassPaidInDoubt();
        PublishingQueueItem free = queuedForFree();
        doAnswer(meanwhile(() -> confirmLate(prepared))).when(blocks).findByTenantIdAndId(TENANT, free.getBlockId());

        queue.cancel(TENANT, BUYER, free.getId());

        assertThat(blocks.findByTenantIdAndId(TENANT, next.getId()).orElseThrow().getFastPassSlots()).isZero();
        assertThat(blocks.findByTenantIdAndId(TENANT, free.getBlockId()).orElseThrow().getBaseSlotsUsed()).isZero();
    }

    @Test
    void fastPassThatMovedAnEntryItsOwnerThenCancelled_isNotDeliveredAgain() {
        nextBlockFull();
        PreparePaymentResponse prepared = fastPassPaidInDoubt();
        PublishingQueueItem free = queuedForFree();
        confirmLate(prepared);
        queue.cancel(TENANT, BUYER, free.getId());
        template.updateFirst(Query.query(Criteria.where("_id").is(prepared.orderId())),
                new Update().unset("deliveredAt"), "orders");

        watchdog.run();

        assertThat(placesOfMine()).singleElement().satisfies(item -> assertThat(item.isActive()).isFalse());
        assertThat(order(prepared.orderId()).get("deliveredAt")).isNotNull();
    }

    /** The process stopped between locking the block and freezing its entries, or between reserving a place and taking it. */
    @ParameterizedTest
    @ValueSource(strings = {"LOCKED", "PUBLISHED"})
    void fastPassThatItsBlockLeftBehind_isPublishedAllTheSame(String block) {
        nextBlockFull();
        submit(fastPass(wallet), wallet);
        PublishingQueueItem item = placesOfMine().getFirst();
        moveBlock(item, now().minusSeconds(1));
        set("publishing_blocks", item.getBlockId(), "status", block);

        scheduler.run();

        assertThat(placesOfMine().getFirst().getStatus()).isEqualTo(PublishingQueueItemStatus.PUBLISHED);
        assertThat(feed()).contains("mine");
        assertThat(blocks.findByTenantIdAndId(TENANT, item.getBlockId()).orElseThrow().getStatus())
                .isEqualTo(PublishingBlockStatus.PUBLISHED);
    }

    /** The process stopped between publishing the entry and writing it down in the queue. */
    @Test
    void entryPublishedButNotWrittenDownInTheQueue_isWrittenDownInTheNextCycle() {
        nextBlockFull();
        submit(fastPass(wallet), wallet);
        PublishingQueueItem item = placesOfMine().getFirst();
        moveBlock(item, now().minusSeconds(1));
        entries.addSpacePublication(TENANT, "mine", SPACE, now());

        scheduler.run();

        assertThat(placesOfMine().getFirst().getStatus()).isEqualTo(PublishingQueueItemStatus.PUBLISHED);
    }

    @RepeatedTest(10)
    void blockPublishedByTwoInstancesAtOnce_leavesEveryEntryPublished() throws Exception {
        nextBlockFull();
        submit(fastPass(wallet), wallet);
        moveBlock(placesOfMine().getFirst(), now().minusSeconds(1));
        CyclicBarrier start = new CyclicBarrier(2);
        try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
            List<Future<?>> instances = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                instances.add(threads.submit(() -> {
                    start.await();
                    scheduler.run();
                    return null;
                }));
            }
            for (Future<?> instance : instances) {
                instance.get();
            }
        }
        scheduler.run();

        assertThat(feed()).containsExactly("free-1", "free-2", "mine");
        assertThat(template.find(new Query(), Document.class, "publishing_queue_items"))
                .extracting(item -> item.getString("status")).containsOnly("PUBLISHED");
    }

    /** A price change, the thumbnail callback, moderation: they load the entry, and save all of it back. */
    @Test
    void savingACopyLoadedBeforeTheEntryWasPublished_doesNotTakeItOutOfTheSpace() {
        nextBlockFull();
        submit(fastPass(wallet), wallet);
        Entry loadedBefore = entries.findByTenantIdAndId(TENANT, "mine").orElseThrow();
        moveBlock(placesOfMine().getFirst(), now().minusSeconds(1));
        scheduler.run();
        assertThat(feed()).contains("mine");

        loadedBefore.setTitle("Edited meanwhile");
        Entry saved = entries.save(loadedBefore);

        assertThat(feed()).contains("mine");
        assertThat(saved.getTitle()).isEqualTo("Edited meanwhile");
        assertThat(saved.getSpaceIds()).containsExactly(SPACE);
        assertThat(entries.findByTenantIdAndId(TENANT, "mine").orElseThrow().getTitle()).isEqualTo("Edited meanwhile");
    }

    @Test
    void savingTheEntryWhileItIsBeingPublished_losesNeither() {
        Entry edited = entries.findByTenantIdAndId(TENANT, "content").orElseThrow();
        edited.setTitle("Edited meanwhile");
        MongoTemplate slow = spy(template);
        doAnswer(meanwhile(() -> entries.addSpacePublication(TENANT, "content", SPACE, now())))
                .when(slow).findOne(any(), eq(Document.class), eq("entries"));

        new EntryRepositoryImpl(new MongoRepositoryFactory(template).getRepository(EntryMongoRepository.class,
                new EntryMongoRepositoryCustomImpl(template)), new EntryMapperImpl(), slow).save(edited);

        assertThat(feed()).containsExactly("content");
        assertThat(entries.findByTenantIdAndId(TENANT, "content").orElseThrow().getTitle())
                .isEqualTo("Edited meanwhile");
    }

    /** Whoever reports an entry while it waits for its block does not take from its author what they paid for. */
    @ParameterizedTest
    @EnumSource(value = EntryStatus.class, names = {"IN_REVIEW", "SUSPENDED", "REJECTED", "DRAFT", "APPROVED"})
    void entryHeldByModerationWhenItsBlockIsPublished_keepsItsPlace_andIsPublishedOnceItMay(EntryStatus held) {
        nextBlockFull();
        submit(fastPass(wallet), wallet);
        PublishingQueueItem item = placesOfMine().getFirst();
        moveBlock(item, now().minusSeconds(1));
        set("entries", "mine", "status", held.name());

        scheduler.run();
        scheduler.run();

        assertThat(feed()).containsExactly("free-1", "free-2"); // the block does not wait for it
        assertThat(blocks.findByTenantIdAndId(TENANT, item.getBlockId()).orElseThrow().getStatus())
                .isEqualTo(PublishingBlockStatus.PUBLISHED);
        assertThat(placesOfMine()).singleElement().satisfies(place -> assertThat(place.isActive()).isTrue());
        assertThat(items.countActiveBySpace(TENANT, SPACE, now())).isZero(); // nor is it ahead of anybody
        assertThat(items.countActiveBySpaceBeforeSequence(TENANT, SPACE, 100, now())).isZero();

        set("entries", "mine", "status", EntryStatus.PUBLISHED.name());
        scheduler.run();
        assertThat(feed()).doesNotContain("mine"); // it is not looked at in every cycle
        set("publishing_queue_items", item.getId(), "heldUntil", now().minusSeconds(1));
        save("released-meanwhile", "author-3");
        entries.addSpacePublication(TENANT, "released-meanwhile", SPACE, now().minusSeconds(1));
        scheduler.run();

        assertThat(feed()).startsWith("mine", "released-meanwhile"); // on top, as any entry just published
        assertThat(placesOfMine().getFirst().getStatus()).isEqualTo(PublishingQueueItemStatus.PUBLISHED);
    }

    @ParameterizedTest
    @EnumSource(value = EntryStatus.class, names = {"UNLISTED", "ARCHIVED", "DELETED"})
    void entryWithdrawnByItsAuthor_givesUpItsPlace(EntryStatus withdrawn) {
        nextBlockFull();
        submit(fastPass(wallet), wallet);
        moveBlock(placesOfMine().getFirst(), now().minusSeconds(1));
        set("entries", "mine", "status", withdrawn.name());

        scheduler.run();

        assertThat(feed()).containsExactly("free-1", "free-2");
        assertThat(placesOfMine().getFirst().isActive()).isFalse();
    }

    @Test
    void feeForAnEntryThatCannotBePublishedNow_isNotCharged() {
        PublishingQueueItem item = mineQueuedSecond();
        PreparePaymentResponse prepared = fee(item);
        set("entries", "mine", "status", EntryStatus.IN_REVIEW.name());

        assertRefusedWithoutCharging(prepared, wallet, "ENTITY_NOT_PUBLISHED");
    }

    /** The first one is delivered between the two things that the second one looks at. */
    @Test
    void secondFastPass_isNotChargedIfTheFirstIsDeliveredWhileItIsChecked() {
        nextBlockFull();
        List<PreparePaymentResponse> prepared = preparedAtTheSameTime(this::fastPass, wallet, otherWallet);
        PreparePaymentResponse first = paidInDoubt(prepared.get(0));
        doAnswer(meanwhile(() -> confirmLate(first))).when(items)
                .findActiveByEntityAndSpace(TENANT, PublishingEntityType.ENTRY, "mine", SPACE);

        assertRefusedWithoutCharging(prepared.get(1), otherWallet, "PAYMENT_IN_PROGRESS");
    }

    /** The buyer sees the payment as completed, and the entry still nowhere. */
    private PreparePaymentResponse fastPassPaidAndNotDelivered(int failures) {
        nextBlockFull();
        PreparePaymentResponse paid = fastPass(wallet);
        var delivery = doThrow(new RuntimeException("Mongo down"));
        for (int i = 1; i < failures; i++) {
            delivery = delivery.doThrow(new RuntimeException("Mongo down"));
        }
        delivery.doCallRealMethod().when(queue).applyPaymentEffect(any());
        assertThat(submit(paid, wallet).status()).isEqualTo("COMPLETED");
        assertThat(payments.getOrderStatus(TENANT, BUYER, paid.orderId()).status()).isEqualTo("COMPLETED");
        assertThat(placesOfMine()).isEmpty();
        return paid;
    }

    @Test
    void fastPassPaidAndNotDelivered_isDeliveredToTheBuyerWhoComesBack_insteadOfChargedAgain() {
        fastPassPaidAndNotDelivered(2);

        assertThatThrownBy(() -> fastPass(otherWallet)).hasMessage("PAYMENT_IN_PROGRESS"); // cannot be delivered yet
        assertThatThrownBy(() -> fastPass(otherWallet)).hasMessageStartingWith("Your previous payment went through");
        assertThat(placesOfMine()).singleElement().satisfies(item -> assertThat(item.isFastPass()).isTrue());
        assertThatThrownBy(() -> fastPass(otherWallet)).hasMessage("ALREADY_QUEUED");
    }

    @Test
    void secondFastPass_isNotChargedWhileThePaidOneIsNotDelivered() {
        PreparePaymentResponse paid = fastPassPaidAndNotDelivered(1);
        set("orders", paid.orderId(), "userId", "somebody-else");
        PreparePaymentResponse second = fastPass(otherWallet);
        set("orders", paid.orderId(), "userId", BUYER);

        assertRefusedWithoutCharging(second, otherWallet, "Content already purchased");
    }

    /** An instance that has just started, called every few minutes, may never get past the first page of the history. */
    @Test
    void whatIsNotDeliveredYet_isDeliveredInTheFirstCycle_howeverLongTheHistoryIs() {
        List<Document> history = new ArrayList<>();
        for (int i = 0; i < PaymentReconciliationWatchdog.BACKFILL_PAGE_SIZE; i++) {
            java.util.Date longAgo = java.util.Date.from(Instant.parse("2026-01-01T00:00:00Z").plusSeconds(i));
            history.add(new Document("tenantId", TENANT).append("userId", "buyer-" + i).append("targetType", "TIP")
                    .append("status", "COMPLETED").append("stellarTxHash", "old-" + i)
                    .append("completedAt", longAgo).append("deliveredAt", longAgo));
        }
        template.getCollection("orders").insertMany(history);
        PreparePaymentResponse paid = fastPassPaidAndNotDelivered(1);
        PreparePaymentResponse purchase = purchase(wallet);
        assertThat(submit(purchase, wallet).status()).isEqualTo("COMPLETED");
        template.getCollection("entitlements").deleteMany(new Document()); // the process stopped right before creating it
        template.updateFirst(Query.query(Criteria.where("_id").is(purchase.orderId())),
                new Update().unset("deliveredAt"), "orders");

        watchdog.run();

        assertThat(placesOfMine()).hasSize(1);
        assertThat(accesses()).isEqualTo(1);
        assertThat(List.of(paid, purchase)).allSatisfy(done ->
                assertThat(order(done.orderId()).get("deliveredAt")).isNotNull());
    }

    @Test
    void twoFastPassesForTheSameEntry_chargeOnlyOne() {
        nextBlockFull();
        List<PreparePaymentResponse> both = preparedAtTheSameTime(this::fastPass, wallet, otherWallet);
        payments.lockAndVerify(TENANT, BUYER,
                new SubmitPaymentRequest(both.get(0).orderId(), sign(both.get(0).unsignedXdr(), wallet)));

        assertRefusedWithoutCharging(both.get(1), otherWallet, PaymentService.PAYMENT_IN_PROGRESS);
    }

    // ── publishing payments: a priority fee ─────────────────────

    /** "mine" is second in its block; a fee puts it first. */
    private PublishingQueueItem mineQueuedSecond() {
        save("rival", "author-1");
        save("mine", BUYER);
        queue.enqueue(TENANT, "author-1", PublishingEntityType.ENTRY, "rival", List.of(SPACE));
        queue.enqueue(TENANT, BUYER, PublishingEntityType.ENTRY, "mine", List.of(SPACE));
        return placesOfMine().getFirst();
    }

    private PreparePaymentResponse fee(PublishingQueueItem item) {
        return payments.preparePublishFee(TENANT, BUYER,
                new PreparePublishFeeRequest(item.getId(), wallet.getAccountId(), new BigDecimal("3")));
    }

    private void moveBlock(PublishingQueueItem item, LocalDateTime publishAt) {
        set("publishing_blocks", item.getBlockId(), "publishAt", publishAt);
        set("publishing_blocks", item.getBlockId(), "lockAt",
                publishAt.minusSeconds(PublishingQueueService.LOCK_LEAD_SECONDS));
        template.updateMulti(Query.query(Criteria.where("blockId").is(item.getBlockId())),
                new Update().set("blockPublishAt", publishAt), "publishing_queue_items");
    }

    private List<String> feed() {
        return entries.findByTenantIdAndSpaceIdAndStatus(TENANT, SPACE, EntryStatus.PUBLISHED, PageRequest.of(0, 10))
                .getContent().stream().map(Entry::getId).toList();
    }

    /** Paid in time, with the server unable to confirm it. */
    private PreparePaymentResponse feePaidInDoubt(PublishingQueueItem item) {
        return paidInDoubt(fee(item));
    }

    private PreparePaymentResponse paidInDoubt(PreparePaymentResponse prepared) {
        payments.lockAndVerify(TENANT, BUYER,
                new SubmitPaymentRequest(prepared.orderId(), sign(prepared.unsignedXdr(), wallet)));
        stellar.recordPaid(prepared.unsignedXdr());
        return prepared;
    }

    private void confirmLate(PreparePaymentResponse prepared) {
        set("orders", prepared.orderId(), "expiresAt", now().minusMinutes(10));
        watchdog.run();
        assertThat(order(prepared.orderId()).getString("status")).isEqualTo("COMPLETED");
    }

    private void blockReaches(PublishingQueueItem item, PublishingBlockStatus status) {
        moveBlock(item, status == PublishingBlockStatus.LOCKED ? now().plusSeconds(30) : now().minusSeconds(1));
        scheduler.run();
        assertThat(blocks.findByTenantIdAndId(TENANT, item.getBlockId()).orElseThrow().getStatus()).isEqualTo(status);
    }

    @Test
    void withoutAFee_theBlockIsPublishedInOrderOfArrival() {
        blockReaches(mineQueuedSecond(), PublishingBlockStatus.PUBLISHED);

        assertThat(feed()).containsExactly("rival", "mine");
    }

    @Test
    void feeConfirmedAfterItsBlockLocked_countsAllTheSame() {
        PublishingQueueItem item = mineQueuedSecond();
        PreparePaymentResponse prepared = feePaidInDoubt(item);
        blockReaches(item, PublishingBlockStatus.LOCKED);
        confirmLate(prepared);

        blockReaches(item, PublishingBlockStatus.PUBLISHED);
        assertThat(feed()).containsExactly("mine", "rival");
    }

    @Test
    void feeConfirmedAfterItsBlockWasPublished_putsTheEntryWhereItPaidToBe() {
        PublishingQueueItem item = mineQueuedSecond();
        PreparePaymentResponse prepared = feePaidInDoubt(item);
        blockReaches(item, PublishingBlockStatus.PUBLISHED);
        assertThat(feed()).containsExactly("rival", "mine");

        confirmLate(prepared);

        assertThat(feed()).containsExactly("mine", "rival");
        assertThat(order(prepared.orderId()).get("deliveredAt")).isNotNull();
    }

    /** A payment confirmed at the least convenient moment. */
    private void feeIsConfirmed(String entry, String amount) {
        Order order = new Order();
        order.setId("fee-for-" + entry);
        order.setTenantId(TENANT);
        order.setTargetType(TargetType.PUBLISH_FEE);
        order.setAmountXlm(new BigDecimal(amount));
        order.setPublishQueueItemId(items.findByEntity(TENANT, PublishingEntityType.ENTRY, entry).getFirst().getId());
        queue.applyPaymentEffect(order);
    }

    @Test
    void feeConfirmedWhileAnotherOneReordersTheBlock_isNotUndoneByIt() {
        PublishingQueueItem item = mineQueuedSecond();
        PreparePaymentResponse prepared = feePaidInDoubt(item);
        blockReaches(item, PublishingBlockStatus.PUBLISHED);
        doAnswer(meanwhile(() -> feeIsConfirmed("rival", "5"))).when(items)
                .findByBlockIdAndStatus(TENANT, item.getBlockId(), PublishingQueueItemStatus.PUBLISHED);

        confirmLate(prepared);

        assertThat(feed()).containsExactly("rival", "mine");
    }

    @Test
    void feeConfirmedWhileItsBlockIsBeingPublished_countsEvenIfTheProcessStopsThere() {
        PublishingQueueItem item = mineQueuedSecond();
        moveBlock(item, now().minusSeconds(1));
        doAnswer(call -> {
            feeIsConfirmed("mine", "3");
            call.callRealMethod();
            throw new IllegalStateException("the process stopped here");
        }).when(blocks).tryTransitionStatus(eq(TENANT), eq(item.getBlockId()),
                eq(PublishingBlockStatus.LOCKED), eq(PublishingBlockStatus.PUBLISHED));

        scheduler.run();

        assertThat(feed()).containsExactly("mine", "rival");
    }

    /** The process stopped halfway through the block: "rival" was published, and "mine", which goes first, was not. */
    @Test
    void blockPublishedInTwoCycles_endsUpInTheOrderThatWasPaidFor() {
        PublishingQueueItem item = mineQueuedSecond();
        submit(fee(item), wallet);
        LocalDateTime publishAt = now().minusSeconds(1);
        moveBlock(item, publishAt);
        set("publishing_blocks", item.getBlockId(), "status", "LOCKED");
        entries.addSpacePublication(TENANT, "rival", SPACE, publishAt.plusNanos(1_000_000));
        set("publishing_queue_items", items.findByEntity(TENANT, PublishingEntityType.ENTRY, "rival").getFirst().getId(),
                "status", "PUBLISHED");

        scheduler.run();

        assertThat(feed()).containsExactly("mine", "rival");
    }

    @Test
    void entriesLeftBehindByTheirBlock_arePublishedInTheOrderThatWasPaidFor() {
        PublishingQueueItem item = mineQueuedSecond();
        submit(fee(item), wallet);
        moveBlock(item, now().minusSeconds(1));
        set("publishing_blocks", item.getBlockId(), "status", "PUBLISHED");

        scheduler.run();

        assertThat(feed()).containsExactly("mine", "rival");
    }

    @Test
    void reorderingAPublishedBlock_doesNotTouchAnEntryPublishedAgainLater() {
        PublishingQueueItem item = mineQueuedSecond();
        PreparePaymentResponse prepared = feePaidInDoubt(item);
        blockReaches(item, PublishingBlockStatus.PUBLISHED);
        LocalDateTime later = now().plusMinutes(5);
        set("entries", "rival", "spacePublishedAt." + SPACE, later);

        confirmLate(prepared);

        assertThat(entries.findByTenantIdAndId(TENANT, "rival").orElseThrow().getSpacePublishedAt().get(SPACE))
                .isEqualTo(later);
    }

    @Test
    void feeWhoseDeliveryFailed_isAppliedOnce_withoutAnybodyAsking() {
        PublishingQueueItem item = mineQueuedSecond();
        PreparePaymentResponse prepared = fee(item);
        doThrow(new RuntimeException("Mongo down")).doCallRealMethod().when(queue).applyPaymentEffect(any());
        assertThat(submit(prepared, wallet).status()).isEqualTo("COMPLETED");
        assertThat(placesOfMine().getFirst().getPriorityFeeXlm()).isZero();

        watchdog.run();
        watchdog.run();

        assertThat(placesOfMine().getFirst().getPriorityFeeXlm()).isEqualByComparingTo("3");
    }

    @Test
    void theNetworkStopsTakingAFeeWhenItsBlockLocks() {
        PublishingQueueItem item = mineQueuedSecond();
        LocalDateTime publishAt = now().plusMinutes(4);
        moveBlock(item, publishAt);

        PreparePaymentResponse prepared = fee(item);

        Instant lock = publishAt.minusSeconds(PublishingQueueService.LOCK_LEAD_SECONDS).toInstant(ZoneOffset.UTC);
        Transaction tx = (Transaction) AbstractTransaction.fromEnvelopeXdr(prepared.unsignedXdr(), NETWORK);
        assertThat(Instant.ofEpochSecond(tx.getTimeBounds().getMaxTime().longValue()))
                .isBetween(lock.minusSeconds(3), lock.plusSeconds(1));
        assertThat(orders.findByTenantIdAndId(TENANT, prepared.orderId()).orElseThrow().getExpiresAt()
                .toInstant(ZoneOffset.UTC)).isBetween(lock.minusSeconds(3), lock.plusSeconds(1));
    }

    @Test
    void aFeeWithNoTimeToSignIt_isNotOffered() {
        PublishingQueueItem item = mineQueuedSecond();
        moveBlock(item, now().plusSeconds(PublishingQueueService.LOCK_LEAD_SECONDS + 45));

        assertThatThrownBy(() -> fee(item)).hasMessage("BLOCK_LOCKED");
        assertThat(template.getCollection("orders").countDocuments()).isZero();
    }

    @Test
    void feeForABlockThatLockedBeforeTheSignature_isNotCharged() {
        PublishingQueueItem item = mineQueuedSecond();
        PreparePaymentResponse prepared = fee(item);
        blockReaches(item, PublishingBlockStatus.LOCKED);

        assertRefusedWithoutCharging(prepared, wallet, "BLOCK_LOCKED");
    }
}
