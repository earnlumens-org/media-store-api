package org.earnlumens.mediastore.web.internal;

import org.bson.Document;
import org.earnlumens.mediastore.domain.media.model.OrderStatus;
import org.earnlumens.mediastore.infrastructure.persistence.plan.PlanOrderDocument;
import org.earnlumens.mediastore.infrastructure.persistence.plan.PlanOrderMongoRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.context.WebApplicationContext;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.json.JsonCompareMode.STRICT;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP contract of the Pro-plan purchase surface that admin-api consumes
 * (OBS-I18D8-NB-04). admin-api forwards these answers verbatim to admin-ui, so
 * the JSON asserted here, amounts and dates included, is what the owner's
 * browser parses.
 *
 * <p>Full application context against an ephemeral mongod, nothing mocked.
 * Horizon is unreachable in the test profile: {@code prepare} is exercised
 * through the live order it reuses, and {@code submit} up to the verification
 * of the signed envelope.
 */
@SpringBootTest
@ActiveProfiles("test")
class PlanInternalControllerIntegrationTest {

    private static final String BASE = "/api/internal/plan";
    private static final String SECRET = "test-plan-secret";
    private static final String OWNER = "nb04-owner";
    private static final String WALLET = "GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7";

    @Autowired private WebApplicationContext context;
    @Autowired private FilterChainProxy springSecurityFilterChain;
    @Autowired private MongoTemplate mongoTemplate;
    @Autowired private PlanOrderMongoRepository orders;

    private MockMvc mockMvc;
    private String acme;
    private String globex;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).addFilters(springSecurityFilterChain).build();
        String run = UUID.randomUUID().toString().substring(0, 8);
        acme = tenant("acme-" + run, OWNER);
        globex = tenant("globex-" + run, "nb04-other-owner");
    }

    // ─── Authorization ───────────────────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = {"/prepare", "/submit", "/order-status"})
    void withoutThePlanSecret_everyRouteIsRefused(String path) throws Exception {
        String body = """
                {"tenantId":"%s","ownerOauthUserId":"%s","period":"MONTHLY","buyerWallet":"%s","orderId":"x","signedXdr":"x"}
                """.formatted(acme, OWNER, WALLET);

        for (String secret : new String[]{null, "", "wrong", "test-tenant-cache-secret"}) {
            MockHttpServletRequestBuilder request = json(path, body);
            if (secret != null) request.header("X-Plan-Secret", secret);
            mockMvc.perform(request)
                    .andExpect(status().isForbidden())
                    .andExpect(content().json("{\"error\":\"forbidden\"}", STRICT));
        }
    }

    // ─── prepare ─────────────────────────────────────────────────

    @Test
    void prepare_returnsTheLiveOrder_withItsAmountsAsNumbersAndItsExpiry() throws Exception {
        PlanOrderDocument order = order(acme, OrderStatus.PENDING);

        String body = prepare(acme, OWNER, "monthly", WALLET)
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(content().json("""
                        {"orderId":"%s","unsignedXdr":"AAAA-unsigned","period":"MONTHLY","amountUsd":9.90,
                         "amountXlm":41.6250000,"xlmUsdRate":0.2378378,"memo":"PRO 1M: 41.625 XLM","expiresAt":"%s"}
                        """.formatted(order.getId(), iso(order.getExpiresAt())), STRICT))
                .andReturn().getResponse().getContentAsString();

        // The scale travels too: seven decimals are the unit of the Stellar ledger.
        assertThat(body).contains("\"amountUsd\":9.90,", "\"amountXlm\":41.6250000,", "\"xlmUsdRate\":0.2378378,");
    }

    @Test
    void prepare_isOnlyForTheOwnerOfAnExistingTenant_andAValidRequest() throws Exception {
        error(prepare(globex, OWNER, "MONTHLY", WALLET), 400, "PLAN_OWNER_ONLY");
        error(prepare("missing-tenant", OWNER, "MONTHLY", WALLET), 400, "Tenant not found");
        error(prepare(acme, OWNER, "WEEKLY", WALLET), 400, "period must be MONTHLY or YEARLY");
        error(prepare(acme, OWNER, "MONTHLY", "not-a-wallet"), 400, "Invalid buyer wallet");
    }

    @Test
    void prepare_withAPaymentInFlight_isAConflict() throws Exception {
        order(acme, OrderStatus.PROCESSING);

        error(prepare(acme, OWNER, "MONTHLY", WALLET), 409, "PAYMENT_IN_PROGRESS");
    }

    // ─── submit ──────────────────────────────────────────────────

    @Test
    void submit_ofAnEnvelopeThatIsNotTheOrder_isRefused_andTheOrderFails() throws Exception {
        PlanOrderDocument order = order(acme, OrderStatus.PENDING);

        error(submit(acme, OWNER, order.getId()), 400, "Signed transaction does not match the prepared order");

        assertThat(orders.findById(order.getId()).orElseThrow().getStatus()).isEqualTo("FAILED");
    }

    @Test
    void submit_ofAnotherTenantOrOwner_doesNotFindTheOrder_norTouchesIt() throws Exception {
        PlanOrderDocument order = order(acme, OrderStatus.PENDING);

        error(submit(globex, OWNER, order.getId()), 400, "Order not found");
        error(submit(acme, "nb04-other-owner", order.getId()), 400, "Order not found");

        PlanOrderDocument after = orders.findById(order.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo("PENDING");
        assertThat(after.getSignedXdr()).isNull();
    }

    @Test
    void submit_ofACompletedOrder_isAConflict() throws Exception {
        PlanOrderDocument order = order(acme, OrderStatus.COMPLETED);

        error(submit(acme, OWNER, order.getId()), 409, "Order is not in PENDING state (current: COMPLETED)");
    }

    // ─── order-status ────────────────────────────────────────────

    @Test
    void orderStatus_returnsEveryField_beforeAndAfterThePayment() throws Exception {
        PlanOrderDocument pending = order(acme, OrderStatus.PENDING);
        PlanOrderDocument completed = order(acme, OrderStatus.COMPLETED);

        orderStatus(acme, OWNER, pending.getId())
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {"orderId":"%s","status":"PENDING","period":"MONTHLY","amountUsd":9.90,"amountXlm":41.6250000,
                         "stellarTxHash":null,"completedAt":null}""".formatted(pending.getId()), STRICT));
        orderStatus(acme, OWNER, completed.getId())
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {"orderId":"%s","status":"COMPLETED","period":"MONTHLY","amountUsd":9.90,"amountXlm":41.6250000,
                         "stellarTxHash":"%s","completedAt":"%s"}""".formatted(completed.getId(),
                        completed.getStellarTxHash(), iso(completed.getCompletedAt())), STRICT));
    }

    @Test
    void orderStatus_ofAnotherTenantOrOwner_isNotFound() throws Exception {
        PlanOrderDocument order = order(acme, OrderStatus.COMPLETED);

        error(orderStatus(globex, OWNER, order.getId()), 404, "Order not found");
        error(orderStatus(acme, "nb04-other-owner", order.getId()), 404, "Order not found");
        error(orderStatus(acme, OWNER, "000000000000000000000000"), 404, "Order not found");
    }

    // ─── Request validation ──────────────────────────────────────

    @Test
    void aMissingOrBlankField_isABadRequest() throws Exception {
        refusedBeforeTheService("/prepare", "{\"tenantId\":\"%s\",\"ownerOauthUserId\":\"%s\",\"period\":\"MONTHLY\"}".formatted(acme, OWNER));
        refusedBeforeTheService("/submit", "{\"tenantId\":\"%s\",\"ownerOauthUserId\":\"%s\",\"orderId\":\"x\",\"signedXdr\":\" \"}".formatted(acme, OWNER));
        refusedBeforeTheService("/order-status", "{}");
        refusedBeforeTheService("/order-status", "");
    }

    /** The service answers 400 as well: the resolved exception tells the two apart. */
    private void refusedBeforeTheService(String path, String body) throws Exception {
        perform(path, body)
                .andExpect(status().isBadRequest())
                .andExpect(result -> assertThat(result.getResolvedException()).isInstanceOfAny(
                        MethodArgumentNotValidException.class, HttpMessageNotReadableException.class));
    }

    // ─── Fixtures ────────────────────────────────────────────────

    private ResultActions prepare(String tenantId, String owner, String period, String wallet) throws Exception {
        return perform("/prepare", """
                {"tenantId":"%s","ownerOauthUserId":"%s","period":"%s","buyerWallet":"%s"}"""
                .formatted(tenantId, owner, period, wallet));
    }

    private ResultActions submit(String tenantId, String owner, String orderId) throws Exception {
        return perform("/submit", """
                {"tenantId":"%s","ownerOauthUserId":"%s","orderId":"%s","signedXdr":"AAAA-not-an-envelope"}"""
                .formatted(tenantId, owner, orderId));
    }

    private ResultActions orderStatus(String tenantId, String owner, String orderId) throws Exception {
        return perform("/order-status", """
                {"tenantId":"%s","ownerOauthUserId":"%s","orderId":"%s"}""".formatted(tenantId, owner, orderId));
    }

    private ResultActions perform(String path, String body) throws Exception {
        return mockMvc.perform(json(path, body).header("X-Plan-Secret", SECRET));
    }

    private static MockHttpServletRequestBuilder json(String path, String body) {
        return post(BASE + path).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private static void error(ResultActions result, int status, String message) throws Exception {
        result.andExpect(status().is(status))
                .andExpect(content().json("{\"error\":\"" + message + "\"}", STRICT));
    }

    private String tenant(String subdomain, String owner) {
        mongoTemplate.getCollection("tenants").insertOne(new Document("subdomain", subdomain)
                .append("title", subdomain).append("ownerOauthUserId", owner).append("status", "ACTIVE"));
        return subdomain;
    }

    private PlanOrderDocument order(String tenantId, OrderStatus status) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
        PlanOrderDocument order = new PlanOrderDocument();
        order.setTenantId(tenantId);
        order.setOwnerOauthUserId(OWNER);
        order.setPeriod("MONTHLY");
        order.setAmountUsd(new BigDecimal("9.90"));
        order.setAmountXlm(new BigDecimal("41.6250000"));
        order.setXlmUsdRate(new BigDecimal("0.2378378"));
        order.setStatus(status.name());
        order.setBuyerWallet(WALLET);
        order.setMemo("PRO 1M: 41.625 XLM");
        order.setUnsignedXdr("AAAA-unsigned");
        order.setExpiresAt(now.plusMinutes(5));
        if (status == OrderStatus.COMPLETED) {
            order.setStellarTxHash(UUID.randomUUID().toString().replace("-", "").repeat(2));
            order.setCompletedAt(now.minusMinutes(1));
        }
        return orders.save(order);
    }

    private static String iso(LocalDateTime value) {
        return DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(value);
    }
}
