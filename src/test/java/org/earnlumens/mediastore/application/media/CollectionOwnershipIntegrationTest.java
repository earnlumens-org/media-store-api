package org.earnlumens.mediastore.application.media;

import org.earnlumens.mediastore.domain.media.model.Asset;
import org.earnlumens.mediastore.domain.media.model.AssetStatus;
import org.earnlumens.mediastore.domain.media.model.Collection;
import org.earnlumens.mediastore.domain.media.model.CollectionItem;
import org.earnlumens.mediastore.domain.media.model.CollectionStatus;
import org.earnlumens.mediastore.domain.media.model.CollectionType;
import org.earnlumens.mediastore.domain.media.model.Entitlement;
import org.earnlumens.mediastore.domain.media.model.EntitlementStatus;
import org.earnlumens.mediastore.domain.media.model.Entry;
import org.earnlumens.mediastore.domain.media.model.EntryStatus;
import org.earnlumens.mediastore.domain.media.model.EntryType;
import org.earnlumens.mediastore.domain.media.model.GrantType;
import org.earnlumens.mediastore.domain.media.model.MediaKind;
import org.earnlumens.mediastore.domain.media.model.MediaVisibility;
import org.earnlumens.mediastore.domain.media.model.Order;
import org.earnlumens.mediastore.domain.media.model.OrderStatus;
import org.earnlumens.mediastore.domain.media.model.TargetType;
import org.earnlumens.mediastore.domain.media.repository.AssetRepository;
import org.earnlumens.mediastore.domain.media.repository.CollectionRepository;
import org.earnlumens.mediastore.domain.media.repository.EntitlementRepository;
import org.earnlumens.mediastore.domain.media.repository.EntryRepository;
import org.earnlumens.mediastore.domain.media.repository.OrderRepository;
import org.earnlumens.mediastore.domain.user.model.User;
import org.earnlumens.mediastore.infrastructure.security.jwt.JwtUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * I-04 / EL-MT-005 — a collection only holds, and only releases, entries of
 * its own creator.
 *
 * <p>Full application context against an ephemeral mongod: the security
 * filter chain, the controllers, {@link CollectionService},
 * {@link ContentAccessPolicy}, {@link MediaEntitlementService} and the
 * repositories are the real ones. Nothing is mocked; requests carry access
 * tokens signed by the application itself.
 */
@SpringBootTest
@ActiveProfiles("test")
class CollectionOwnershipIntegrationTest {

    private static final String TENANT = "earnlumens";
    private static final String WALLET = "GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7";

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
    private CollectionRepository collectionRepository;
    @Autowired
    private EntitlementRepository entitlementRepository;
    @Autowired
    private OrderRepository orderRepository;

    private final ObjectMapper json = new ObjectMapper();
    private MockMvc mockMvc;
    private String victim;
    private String attacker;
    private String buyer;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(springSecurityFilterChain)
                .build();
        String run = UUID.randomUUID().toString();
        victim = "i04-victim-" + run;
        attacker = "i04-attacker-" + run;
        buyer = "i04-buyer-" + run;
    }

    // ─── fixtures ──────────────────────────────────────────────

    private String paidEntryOf(String ownerId, EntryStatus status) {
        Entry entry = new Entry();
        entry.setTenantId(TENANT);
        entry.setUserId(ownerId);
        entry.setTitle("I-04 paid work");
        entry.setType(EntryType.IMAGE);
        entry.setStatus(status);
        entry.setVisibility(MediaVisibility.PUBLIC);
        entry.setPaid(true);
        entry.setPriceXlm(new BigDecimal("50"));
        String id = entryRepository.save(entry).getId();

        Asset asset = new Asset();
        asset.setTenantId(TENANT);
        asset.setEntryId(id);
        asset.setR2Key("private/media/" + id + "/full/" + UUID.randomUUID() + "-work.jpg");
        asset.setContentType("image/jpeg");
        asset.setFileName("work.jpg");
        asset.setKind(MediaKind.FULL);
        asset.setStatus(AssetStatus.READY);
        assetRepository.save(asset);
        return id;
    }

    private String collectionOf(String ownerId, CollectionStatus status, String... entryIds) {
        Collection collection = new Collection();
        collection.setTenantId(TENANT);
        collection.setUserId(ownerId);
        collection.setTitle("I-04 bundle");
        collection.setCollectionType(CollectionType.BUNDLE);
        collection.setStatus(status);
        collection.setVisibility(MediaVisibility.PUBLIC);
        collection.setPaid(true);
        collection.setPriceXlm(new BigDecimal("0.1"));
        collection.setSellerWallet(WALLET);
        List<CollectionItem> items = new ArrayList<>();
        for (int i = 0; i < entryIds.length; i++) {
            items.add(new CollectionItem(entryIds[i], i, LocalDateTime.now().minusDays(2)));
        }
        collection.setItems(items);
        return collectionRepository.save(collection).getId();
    }

    /** A purchase of the collection, confirmed on chain. */
    private void purchase(String userId, String collectionId) {
        Order order = new Order();
        order.setTenantId(TENANT);
        order.setUserId(userId);
        order.setTargetType(TargetType.COLLECTION);
        order.setCollectionId(collectionId);
        order.setAmountXlm(new BigDecimal("0.1"));
        order.setStatus(OrderStatus.COMPLETED);
        order.setStellarTxHash(UUID.randomUUID().toString().replace("-", ""));
        order.setCompletedAt(LocalDateTime.now().minusDays(1));
        String orderId = orderRepository.save(order).getId();

        Entitlement entitlement = new Entitlement();
        entitlement.setTenantId(TENANT);
        entitlement.setUserId(userId);
        entitlement.setTargetType(TargetType.COLLECTION);
        entitlement.setCollectionId(collectionId);
        entitlement.setGrantType(GrantType.PURCHASE);
        entitlement.setOrderId(orderId);
        entitlement.setStatus(EntitlementStatus.ACTIVE);
        entitlement.setGrantedAt(LocalDateTime.now().minusDays(1));
        entitlementRepository.save(entitlement);
    }

    private MockHttpServletResponse as(String userId, MockHttpServletRequestBuilder request, String body)
            throws Exception {
        User user = new User();
        user.setOauthUserId(userId);
        user.setUsername(userId);
        user.setDisplayName(userId);
        user.setOauthProvider("x");
        request.header("Authorization", "Bearer " + jwtUtils.generateJwtToken(user));
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return mockMvc.perform(request).andReturn().getResponse();
    }

    private MockHttpServletResponse addItem(String userId, String collectionId, String entryId) throws Exception {
        return as(userId, post("/api/collections/" + collectionId + "/items"), "{\"entryId\":\"" + entryId + "\"}");
    }

    private MockHttpServletResponse entitlement(String userId, String entryId) throws Exception {
        return as(userId, get("/api/media/entitlements/" + entryId), null);
    }

    private JsonNode body(MockHttpServletResponse response) throws Exception {
        return json.readTree(response.getContentAsString());
    }

    private List<String> storedActiveItems(String collectionId) {
        return collectionRepository.findByTenantIdAndId(TENANT, collectionId).orElseThrow()
                .activeItems().stream().map(CollectionItem::getEntryId).toList();
    }

    // ─── write side ────────────────────────────────────────────

    @Test
    void addItem_anotherCreatorsEntry_isRefused_andOwnEntryIsStillAccepted() throws Exception {
        String victimWork = paidEntryOf(victim, EntryStatus.PUBLISHED);
        String victimDraft = paidEntryOf(victim, EntryStatus.DRAFT);
        String ownWork = paidEntryOf(attacker, EntryStatus.PUBLISHED);
        String collectionId = collectionOf(attacker, CollectionStatus.PUBLISHED);

        MockHttpServletResponse foreign = addItem(attacker, collectionId, victimWork);
        assertEquals(400, foreign.getStatus(), foreign.getContentAsString());
        assertEquals("Entry not found: " + victimWork, body(foreign).path("error").asString());
        // A foreign draft answers the same way: its existence and status stay private.
        MockHttpServletResponse foreignDraft = addItem(attacker, collectionId, victimDraft);
        assertEquals(400, foreignDraft.getStatus());
        assertEquals("Entry not found: " + victimDraft, body(foreignDraft).path("error").asString());
        assertTrue(storedActiveItems(collectionId).isEmpty());

        assertEquals(200, addItem(attacker, collectionId, ownWork).getStatus());
        assertEquals(List.of(ownWork), storedActiveItems(collectionId));
    }

    @Test
    void publish_collectionAlreadyHoldingAnotherCreatorsEntry_isRefused() throws Exception {
        String victimWork = paidEntryOf(victim, EntryStatus.PUBLISHED);
        String ownWork = paidEntryOf(attacker, EntryStatus.PUBLISHED);
        String stored = collectionOf(attacker, CollectionStatus.DRAFT, ownWork, victimWork);

        MockHttpServletResponse response = as(attacker, patch("/api/collections/" + stored + "/publish"), null);

        assertEquals(400, response.getStatus(), response.getContentAsString());
        assertEquals("COLLECTION_HAS_FOREIGN_ENTRIES", body(response).path("error").asString());
        assertEquals(CollectionStatus.DRAFT,
                collectionRepository.findByTenantIdAndId(TENANT, stored).orElseThrow().getStatus());
    }

    // ─── read side: what is already stored grants nothing ──────

    @Test
    void buyerOfAnotherCreatorsCollection_doesNotUnlockTheEntry_buyerOfTheOwnersCollectionDoes() throws Exception {
        String victimWork = paidEntryOf(victim, EntryStatus.PUBLISHED);
        // Stored before the write-side check existed.
        String fraudulent = collectionOf(attacker, CollectionStatus.PUBLISHED, victimWork);
        purchase(buyer, fraudulent);

        MockHttpServletResponse denied = entitlement(buyer, victimWork);
        assertEquals(403, denied.getStatus(), denied.getContentAsString());
        assertEquals("DENIED_LOCKED", body(denied).path("reason").asString());

        // Same entry, same shape of purchase, through its own creator's collection.
        String legitimate = collectionOf(victim, CollectionStatus.PUBLISHED, victimWork);
        String legitimateBuyer = buyer + "-legit";
        purchase(legitimateBuyer, legitimate);

        MockHttpServletResponse allowed = entitlement(legitimateBuyer, victimWork);
        assertEquals(200, allowed.getStatus(), allowed.getContentAsString());
        assertTrue(body(allowed).path("allowed").asBoolean());
        // …and the first buyer is still locked out.
        assertEquals(403, entitlement(buyer, victimWork).getStatus());
    }
}
