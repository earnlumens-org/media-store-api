package org.earnlumens.mediastore.application.payment;

import org.earnlumens.mediastore.application.payment.StellarTransactionService.ChainVerdict;
import org.earnlumens.mediastore.application.payment.StellarTransactionService.SubmissionOutcome;
import org.earnlumens.mediastore.domain.media.model.Order;
import org.earnlumens.mediastore.infrastructure.config.StellarConfig;
import org.earnlumens.mediastore.infrastructure.stellar.HorizonServerPool;
import org.earnlumens.mediastore.support.FakeStellarNetwork;
import org.earnlumens.mediastore.support.FakeStellarNetwork.SubmitMode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.stellar.sdk.Account;
import org.stellar.sdk.Asset;
import org.stellar.sdk.KeyPair;
import org.stellar.sdk.Memo;
import org.stellar.sdk.Network;
import org.stellar.sdk.Server;
import org.stellar.sdk.Transaction;
import org.stellar.sdk.TransactionBuilder;
import org.stellar.sdk.operations.PaymentOperation;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PCI-01 / PCI-55 — what {@link StellarTransactionService#verifyTransactionOnChain}
 * concludes from what Horizon nodes really answer. The real SDK talks HTTP to
 * {@link FakeStellarNetwork}: no verdict is stubbed. The rule under test is that
 * "could not read" and "not found yet" are never reported as "was not paid".
 */
class StellarTransactionServiceChainVerdictTest {

    private static final KeyPair BUYER_KEYS = KeyPair.random();
    private static final String BUYER = BUYER_KEYS.getAccountId();
    /** The transaction of the order: it needs the next sequence number of the buyer's account. */
    private static final Transaction PREPARED = signed(BUYER_KEYS, 1_000L);
    private static final String XDR = PREPARED.toEnvelopeXdrBase64();
    private static final String HASH = HexFormat.of().formatHex(PREPARED.hash());

    private FakeStellarNetwork stellar;
    private Map<String, Server> servers;
    private HorizonServerPool pool;
    private StellarTransactionService service;

    @BeforeEach
    void setUp() {
        stellar = new FakeStellarNetwork(3);
        servers = stellar.urls().stream().collect(Collectors.toMap(Function.identity(), Server::new));
        forgetCooldowns();
    }

    private void forgetCooldowns() {
        StellarConfig config = new StellarConfig();
        config.setNetworkPassphrase(FakeStellarNetwork.PASSPHRASE);
        pool = new HorizonServerPool(stellar.urls(), servers::get);
        service = new StellarTransactionService(config, pool);
    }

    /** As a submission without an answer leaves it: healthy, but set aside for a while. */
    private void coolDown(int node) {
        pool.reportSubmitFailure(servers.get(stellar.urls().get(node)), new IOException("timeout"));
    }

    @AfterEach
    void tearDown() {
        stellar.close();
    }

    private static Order order(LocalDateTime expiresAt) {
        Order order = new Order();
        order.setId("order1");
        order.setBuyerWallet(BUYER);
        order.setStellarTxHash(HASH);
        order.setUnsignedXdr(XDR);
        order.setExpiresAt(expiresAt);
        return order;
    }

    private static LocalDateTime minutesAgo(long minutes) {
        return LocalDateTime.now(ZoneOffset.UTC).minusMinutes(minutes);
    }

    private ChainVerdict verify(LocalDateTime expiresAt) {
        return service.verifyTransactionOnChain(HASH, order(expiresAt));
    }

    // ── what is established ─────────────────────────────────────

    @Test
    void applied_isConfirmed_withASingleLookup() {
        stellar.recordPaid(XDR);

        assertThat(verify(minutesAgo(-4))).isEqualTo(ChainVerdict.CONFIRMED);
        assertThat(stellar.node(0).lookups()).isEqualTo(1);
        assertThat(stellar.node(1).lookups()).isZero();
    }

    @Test
    void includedButFailed_isFinal_evenWithTheWindowOpen() {
        stellar.recordFailed(XDR);

        assertThat(verify(minutesAgo(-4))).isEqualTo(ChainVerdict.FAILED_ON_CHAIN);
    }

    @Test
    void absentWithTheLedgerPastTheWindow_neverLanded() {
        assertThat(verify(minutesAgo(10))).isEqualTo(ChainVerdict.NEVER_LANDED);
    }

    // ── what is not ─────────────────────────────────────────────

    @Test
    void absentWithTheWindowOpen_isUndetermined() {
        assertThat(verify(minutesAgo(-4))).isEqualTo(ChainVerdict.UNDETERMINED);
    }

    @Test
    void absentRightAfterTheWindow_isUndetermined_untilTheMarginElapses() {
        assertThat(verify(minutesAgo(1))).isEqualTo(ChainVerdict.UNDETERMINED);
    }

    @Test
    void withoutAKnownWindow_absenceIsNeverProven() {
        assertThat(verify(null)).isEqualTo(ChainVerdict.UNDETERMINED);
    }

    @Test
    void nodesBehindTheWindow_proveNothing() {
        stellar.recordPaid(XDR);
        stellar.everyNode(n -> n.stuckSince(Instant.now().minus(11, ChronoUnit.MINUTES)));

        assertThat(verify(minutesAgo(10))).isEqualTo(ChainVerdict.UNDETERMINED);
    }

    // ── the proof: what became of the sequence number ───────────

    @Test
    void aPaymentMissingFromEveryHistory_isNeverTakenForUnpaid_becauseItsNumberWasUsed() {
        // The scenario that used to need luck: every node complete, up to date, and without the payment.
        stellar.recordPaid(XDR);
        stellar.everyNode(FakeStellarNetwork.Node::hidesTransactions);

        assertThat(verify(minutesAgo(60))).isEqualTo(ChainVerdict.UNDETERMINED);
    }

    @Test
    void aPaymentMissingFromAHistoryThatHasWhatCameBeforeAndAfter_isNotTakenForUnpaid() {
        stellar.hadATransactionBefore(BUYER);
        stellar.recordPaid(XDR);
        stellar.useNextSequence(BUYER);
        stellar.everyNode(FakeStellarNetwork.Node::hidesPayments);

        assertThat(verify(minutesAgo(60))).isEqualTo(ChainVerdict.UNDETERMINED);
    }

    @Test
    void theHistoryOfTheNodesDoesNotMatter_whileTheNumberIsUnused() {
        stellar.everyNode(n -> n.keepsHistorySince(Instant.now().minus(34, ChronoUnit.DAYS)));

        assertThat(verify(LocalDateTime.now(ZoneOffset.UTC).minusDays(400))).isEqualTo(ChainVerdict.NEVER_LANDED);
    }

    @ParameterizedTest(name = "successful={0}")
    @ValueSource(booleans = {true, false})
    void anotherTransactionUsedTheNumber_soThisOneNeverLanded(boolean successful) {
        stellar.useNextSequence(BUYER, successful, Instant.now());
        stellar.useNextSequence(BUYER);

        assertThat(verify(minutesAgo(10))).isEqualTo(ChainVerdict.NEVER_LANDED);
    }

    @Test
    void theTransactionThatUsedTheNumber_isFoundHoweverManyCameAfter() {
        for (int i = 0; i < 450; i++) {
            stellar.useNextSequence(BUYER);
        }
        assertThat(verify(minutesAgo(10))).isEqualTo(ChainVerdict.NEVER_LANDED);
    }

    @Test
    void whenTheTransactionThatUsedTheNumberIsTooOldForTheNodes_nothingIsConcluded() {
        stellar.useNextSequence(BUYER, true, Instant.now().minus(200, ChronoUnit.DAYS));
        stellar.node(0).keepsHistorySince(Instant.now().minus(90, ChronoUnit.DAYS));
        stellar.node(2).keepsHistorySince(Instant.now().minus(32, ChronoUnit.DAYS));
        assertThat(verify(LocalDateTime.now(ZoneOffset.UTC).minusDays(200))).isEqualTo(ChainVerdict.UNDETERMINED);

        stellar.node(2).keepsHistorySince(Instant.now().minus(300, ChronoUnit.DAYS));
        assertThat(verify(LocalDateTime.now(ZoneOffset.UTC).minusDays(200)))
                .isEqualTo(ChainVerdict.NEVER_LANDED_NOT_UNANIMOUS);
    }

    @Test
    void aNumberSkippedWithoutAnyTransaction_isNotTakenForUnpaid() {
        stellar.skipSequence(BUYER);

        assertThat(verify(minutesAgo(10))).isEqualTo(ChainVerdict.UNDETERMINED);
    }

    @Test
    void anAccountThatNoLongerExists_isJudgedByItsHistory() {
        stellar.useNextSequence(BUYER);
        stellar.removeAccount(BUYER);
        assertThat(verify(minutesAgo(10))).isEqualTo(ChainVerdict.NEVER_LANDED);

        stellar.everyNode(FakeStellarNetwork.Node::hidesTransactions);
        assertThat(verify(minutesAgo(10))).isEqualTo(ChainVerdict.UNDETERMINED);
    }

    @Test
    void twoNodesThatStateAFalsehood_areOverruledByOneThatOnlyKnowsTheAccount() {
        stellar.recordPaid(XDR);
        stellar.node(0).statesThatNothingHappened();
        stellar.node(1).statesThatNothingHappened();
        stellar.node(2).hidesTransactions();
        assertThat(verify(minutesAgo(10))).isEqualTo(ChainVerdict.UNDETERMINED);

        coolDown(2);
        assertThat(verify(minutesAgo(10))).isEqualTo(ChainVerdict.UNDETERMINED);
    }

    @Test
    void anUnusedNumber_provesNothing_ifTheAnswerDoesNotSayFromWhichLedgerItIs() {
        stellar.node(0).doesNotNameItsLedger();
        assertThat(verify(minutesAgo(10))).isEqualTo(ChainVerdict.NEVER_LANDED_NOT_UNANIMOUS);

        stellar.node(1).doesNotNameItsLedger();
        assertThat(verify(minutesAgo(10))).isEqualTo(ChainVerdict.UNDETERMINED);
    }

    /** OBS-R3-NB-01: a number already used stays used, whichever ledger the answer is from. */
    @Test
    void aUsedNumber_countsEvenIfTheAnswerDoesNotSayFromWhichLedgerItIs() {
        stellar.useNextSequence(BUYER);
        stellar.everyNode(FakeStellarNetwork.Node::doesNotNameItsLedger);
        assertThat(verify(minutesAgo(10))).isEqualTo(ChainVerdict.NEVER_LANDED);
    }

    @Test
    void aUsedNumberThatTheNodeCannotExplain_overrulesTheOthers_evenWithoutSayingFromWhichLedgerItIs() {
        stellar.recordPaid(XDR);
        stellar.node(0).statesThatNothingHappened();
        stellar.node(1).statesThatNothingHappened();
        stellar.node(2).hidesTransactions().doesNotNameItsLedger();

        assertThat(verify(minutesAgo(10))).isEqualTo(ChainVerdict.UNDETERMINED);
    }

    @Test
    void aUsedNumberThatTheNodeCannotExplain_overrulesTheOthers_evenIfItCannotBeAskedAgain() {
        stellar.recordPaid(XDR);
        stellar.node(0).statesThatNothingHappened();
        stellar.node(1).statesThatNothingHappened();
        stellar.node(2).hidesTransactions().answersOnlyOneMoreLookup();

        assertThat(verify(minutesAgo(10))).isEqualTo(ChainVerdict.UNDETERMINED);
    }

    @Test
    void withoutThePreparedTransaction_orWithAnotherOne_absenceIsNeverProven() {
        Order order = order(minutesAgo(10));
        for (String xdr : new String[]{null, "not an xdr", signed(BUYER_KEYS, 1_000L).toEnvelopeXdrBase64()}) {
            order.setUnsignedXdr(xdr);
            assertThat(service.verifyTransactionOnChain(HASH, order)).isEqualTo(ChainVerdict.UNDETERMINED);
        }
    }

    @Test
    void nodesOfAnotherNetwork_proveNothing() {
        stellar.everyNode(n -> n.servesNetwork(OTHER_NETWORK));

        assertThat(verify(minutesAgo(10))).isEqualTo(ChainVerdict.UNDETERMINED);
    }

    static Stream<Arguments> unusableAnswers() {
        return Stream.of(
                unusable("400", n -> n.answersEverythingWith(400, "{\"status\":400}")),
                unusable("401 expired credentials", n -> n.answersEverythingWith(401, "{\"message\":\"no key\"}")),
                unusable("403 quota", n -> n.answersEverythingWith(403, "Forbidden")),
                unusable("404 of a gateway, not Horizon's", n -> n.answersEverythingWith(404, "<html>404</html>")),
                unusable("404 with an unrelated body", n -> n.answersEverythingWith(404, "{\"message\":\"no route\"}")),
                unusable("429", n -> n.answersEverythingWith(429, "{}")),
                unusable("500", n -> n.answersEverythingWith(500, "{}")),
                unusable("503", n -> n.answersEverythingWith(503, "unavailable")),
                unusable("504", n -> n.answersEverythingWith(504, "{\"status\":504}")),
                unusable("200 that is not JSON", n -> n.answersEverythingWith(200, "<html>maintenance</html>")),
                unusable("200 without a body", n -> n.answersEverythingWith(200, "")),
                unusable("connection cut half way", FakeStellarNetwork.Node::dropsConnections));
    }

    private static Arguments unusable(String name, Consumer<FakeStellarNetwork.Node> failure) {
        return Arguments.of(org.junit.jupiter.api.Named.of(name, failure));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unusableAnswers")
    void whenNoNodeCanBeRead_nothingIsConcluded(Consumer<FakeStellarNetwork.Node> failure) {
        stellar.recordPaid(XDR);
        stellar.everyNode(failure);

        assertThat(verify(minutesAgo(60))).isEqualTo(ChainVerdict.UNREADABLE);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unusableAnswers")
    void aPaymentIsFound_whateverIsWrongWithThePrimaryNode(Consumer<FakeStellarNetwork.Node> failure) {
        stellar.recordPaid(XDR);
        failure.accept(stellar.node(0));

        assertThat(verify(minutesAgo(60))).isEqualTo(ChainVerdict.CONFIRMED);
    }

    @Test
    void refusedConnections_areUnreadable() {
        stellar.close();

        assertThat(verify(minutesAgo(60))).isEqualTo(ChainVerdict.UNREADABLE);
    }

    @Test
    void notFoundInTheFirstTwoNodes_theThirdOneStillConfirms() {
        stellar.recordPaid(XDR);
        stellar.node(0).statesThatNothingHappened();
        stellar.node(1).statesThatNothingHappened();

        // Node 0 even "proves" the absence: a node that has the transaction prevails.
        assertThat(verify(minutesAgo(60))).isEqualTo(ChainVerdict.CONFIRMED);
    }

    @Test
    void aNodeThatIngestsThePaymentBetweenTwoReads_isNotTakenAsProofOfAbsence() {
        stellar.recordPaid(XDR);
        stellar.node(0).ingestsAfterTheFirstLookup();
        stellar.node(1).hidesTransactions();
        stellar.node(2).hidesTransactions();

        assertThat(verify(minutesAgo(10))).isEqualTo(ChainVerdict.CONFIRMED);
    }

    @Test
    void theWordOfASingleNode_isNotEnoughWhileTheOthersAreDown() {
        stellar.recordPaid(XDR);
        stellar.node(0).statesThatNothingHappened();
        stellar.node(1).answersEverythingWith(503, "{}");
        stellar.node(2).answersEverythingWith(503, "{}");
        assertThat(verify(minutesAgo(60))).isEqualTo(ChainVerdict.UNDETERMINED);
    }

    @Test
    void oneNodeOutOfService_doesNotKeepUnpaidOrdersOpen() {
        stellar.node(0).answersEverythingWith(401, "{}");

        assertThat(verify(minutesAgo(60))).isEqualTo(ChainVerdict.NEVER_LANDED_NOT_UNANIMOUS);
    }

    @Test
    void theOnlyConfiguredNode_isEnough() {
        StellarConfig config = new StellarConfig();
        config.setNetworkPassphrase(FakeStellarNetwork.PASSPHRASE);
        service = new StellarTransactionService(config,
                new HorizonServerPool(stellar.urls().subList(0, 1), Server::new));

        assertThat(verify(minutesAgo(60))).isEqualTo(ChainVerdict.NEVER_LANDED);
    }

    @Test
    void anOrderWithoutATransaction_isLeftAloneOnlyWhileItsWindowLasts() {
        assertThat(service.verifyTransactionOnChain(null, order(minutesAgo(-4)))).isEqualTo(ChainVerdict.UNDETERMINED);
        assertThat(service.verifyTransactionOnChain(null, order(minutesAgo(10)))).isEqualTo(ChainVerdict.NEVER_LANDED);
        assertThat(service.verifyTransactionOnChain(null, order(null))).isEqualTo(ChainVerdict.NEVER_LANDED);
        assertThat(stellar.node(0).lookups()).isZero();
    }

    @Test
    void anIncoherentAnswer_neverClosesNorCompletes() {
        stellar.node(2).answersLookupsWith(200,
                FakeStellarNetwork.transactionJson(HASH, true, KeyPair.random().getAccountId()));

        assertThat(verify(minutesAgo(60))).isEqualTo(ChainVerdict.UNDETERMINED);
    }

    /** OBS-R3-NB-03: someone else paid the fee of the buyer's transaction, and the node names the wrapper first. */
    @Test
    void aPaymentWrappedInAFeeBump_isRecognised() {
        stellar.everyNode(n -> n.answersLookupsWith(200, FakeStellarNetwork
                .transactionJson("ab".repeat(32), true, BUYER)
                .replaceFirst("\\}$", ",\"inner_transaction\":{\"hash\":\"" + HASH + "\"}}")));

        assertThat(verify(minutesAgo(60))).isEqualTo(ChainVerdict.CONFIRMED);
    }

    @Test
    void anAnswerWithoutResult_isNotAFailedPayment() {
        stellar.everyNode(n -> n.answersLookupsWith(200, FakeStellarNetwork.transactionJson(HASH, null, BUYER)));

        assertThat(verify(minutesAgo(60))).isEqualTo(ChainVerdict.UNDETERMINED);
    }

    @Test
    void afterAnOutage_theSamePaymentIsConfirmed() {
        stellar.recordPaid(XDR);
        stellar.everyNode(n -> n.answersEverythingWith(503, "{}"));
        assertThat(verify(minutesAgo(60))).isEqualTo(ChainVerdict.UNREADABLE);

        // Every node is still in its cooldown: they are asked all the same.
        stellar.everyNode(FakeStellarNetwork.Node::healthy);
        assertThat(verify(minutesAgo(60))).isEqualTo(ChainVerdict.CONFIRMED);
    }

    // ── BLQ-01: what does not prove an absence cannot support one ─

    private static final String OTHER_NETWORK = "Public Global Stellar Network ; September 2015";

    /** A node that hides the transaction, next to one whose "not found" says nothing. */
    static Stream<Arguments> nodesThatCannotKnow() {
        Consumer<FakeStellarNetwork.Node> behind = n -> n.stuckSince(Instant.now().minus(30, ChronoUnit.MINUTES));
        Consumer<FakeStellarNetwork.Node> replica =
                n -> n.answersFromAReplicaStuckSince(Instant.now().minus(30, ChronoUnit.MINUTES));
        Consumer<FakeStellarNetwork.Node> pruned = FakeStellarNetwork.Node::hidesTransactions;
        Consumer<FakeStellarNetwork.Node> foreign = n -> n.statesThatNothingHappened().servesNetwork(OTHER_NETWORK);
        return Stream.of(Arguments.of("behind", behind), Arguments.of("a replica behind", replica),
                Arguments.of("pruned", pruned),
                Arguments.of("of another network", foreign));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("nodesThatCannotKnow")
    void aNodeThatCannotKnow_doesNotSecondTheProofOfAnother_inAnyOrder(
            String name, Consumer<FakeStellarNetwork.Node> cannotKnow) {
        stellar.recordPaid(XDR);
        for (int[] roles : new int[][]{{0, 1, 2}, {1, 0, 2}, {2, 1, 0}, {0, 2, 1}}) {
            stellar.everyNode(StellarTransactionServiceChainVerdictTest::restore);
            forgetCooldowns();
            stellar.node(roles[0]).statesThatNothingHappened();
            cannotKnow.accept(stellar.node(roles[1]));
            stellar.node(roles[2]).answersEverythingWith(503, "{}");

            assertThat(verify(minutesAgo(10))).isEqualTo(ChainVerdict.UNDETERMINED);
        }
    }

    @Test
    void aNodeInCooldown_isAskedBeforeTheOthersCloseAnOrder() {
        stellar.recordPaid(XDR);
        stellar.node(0).statesThatNothingHappened();
        stellar.node(1).statesThatNothingHappened();
        coolDown(2);

        assertThat(verify(minutesAgo(10))).isEqualTo(ChainVerdict.CONFIRMED);
    }

    @Test
    void aNodeInCooldown_isNotAskedWhileThereIsNothingToClose() {
        coolDown(2);

        assertThat(verify(minutesAgo(-4))).isEqualTo(ChainVerdict.UNDETERMINED);
        assertThat(stellar.node(2).lookups()).isZero();
    }

    /** Everything a node may be when asked about a payment. */
    private enum State {
        HEALTHY, HEALTHY_BUT_COOLING, HOLE_IN_ITS_HISTORY, LACKS_ONLY_THE_PAYMENT, BEHIND, REPLICA_BEHIND,
        OTHER_NETWORK, DOWN, STATES_A_FALSEHOOD;

        /** Whether it knows the ledger as it is now, with or without its history. */
        boolean knowsTheAccount() {
            return this == HEALTHY || this == HEALTHY_BUT_COOLING || this == HOLE_IN_ITS_HISTORY
                    || this == LACKS_ONLY_THE_PAYMENT;
        }
    }

    private static void restore(FakeStellarNetwork.Node node) {
        node.healthy().servesNetwork(FakeStellarNetwork.PASSPHRASE);
    }

    private void put(int index, State state) {
        FakeStellarNetwork.Node node = stellar.node(index);
        restore(node);
        switch (state) {
            case HEALTHY -> { }
            case HEALTHY_BUT_COOLING -> coolDown(index);
            case HOLE_IN_ITS_HISTORY -> node.hidesTransactions();
            case LACKS_ONLY_THE_PAYMENT -> node.hidesPayments();
            case BEHIND -> node.stuckSince(Instant.now().minus(30, ChronoUnit.MINUTES));
            case REPLICA_BEHIND -> node.answersFromAReplicaStuckSince(Instant.now().minus(30, ChronoUnit.MINUTES));
            case OTHER_NETWORK -> node.statesThatNothingHappened().servesNetwork(OTHER_NETWORK);
            case DOWN -> node.answersEverythingWith(503, "{}");
            case STATES_A_FALSEHOOD -> node.statesThatNothingHappened();
        }
    }

    private List<List<State>> everyCombination() {
        List<List<State>> all = new ArrayList<>();
        for (State a : State.values()) {
            for (State b : State.values()) {
                for (State c : State.values()) {
                    all.add(List.of(a, b, c));
                }
            }
        }
        return all;
    }

    private static long count(List<State> states, Predicate<State> which) {
        return states.stream().filter(which).count();
    }

    /**
     * Every combination of states of the three nodes, with the order paid. It is
     * closed as unpaid only if two providers affirm at once a false state of the
     * buyer's account and the third says nothing: no lag, hole, pruning, cut or
     * foreign network does it, however many nodes suffer it at the same time. And
     * then it is known that one said nothing, so the buyer is not charged again:
     * that would take the same falsehood from all three.
     */
    @Test
    void noCombinationOfNodes_closesAPaidOrder_unlessTwoStateTheSameFalsehoodAndNoneCanDenyIt() {
        stellar.hadATransactionBefore(BUYER);
        stellar.recordPaid(XDR);
        stellar.useNextSequence(BUYER);
        List<String> wrong = new ArrayList<>();
        for (List<State> states : everyCombination()) {
            ChainVerdict verdict = verdictWith(states);
            long lying = count(states, State.STATES_A_FALSEHOOD::equals);
            boolean allowed = lying >= 2 && count(states, State::knowsTheAccount) == 0;
            if (verdict == ChainVerdict.FAILED_ON_CHAIN || verdict.isUnpaidForGood() != allowed
                    || (verdict == ChainVerdict.NEVER_LANDED) != (lying == 3)
                    || (states.contains(State.HEALTHY) && verdict != ChainVerdict.CONFIRMED)) {
                wrong.add(states + " -> " + verdict);
            }
        }
        assertThat(wrong).isEmpty();
    }

    /**
     * The same with the order unpaid: two nodes that know are enough to close it, and fewer never are. With
     * the three of them, the buyer can also pay at once from any wallet.
     */
    @Test
    void twoNodesThatKnow_closeAnUnpaidOrder_andFewerDoNot() {
        List<String> wrong = new ArrayList<>();
        for (List<State> states : everyCombination()) {
            // Nothing happened, so the node that says so tells the truth.
            long know = count(states, s -> s.knowsTheAccount() || s == State.STATES_A_FALSEHOOD);
            long knowAndAreAsked = know - count(states, State.HEALTHY_BUT_COOLING::equals);
            // One that is cooling down is asked if the others are about to close the order, or if there are no others.
            boolean everyoneIsAsked = knowAndAreAsked >= 2 || knowAndAreAsked == 0;
            ChainVerdict verdict = verdictWith(states);
            if (verdict == ChainVerdict.CONFIRMED || (verdict.isUnpaidForGood() && know < 2)
                    || (!verdict.isUnpaidForGood() && knowAndAreAsked >= 2)
                    || (verdict == ChainVerdict.NEVER_LANDED) != (know == 3 && everyoneIsAsked)) {
                wrong.add(states + " -> " + verdict);
            }
        }
        assertThat(wrong).isEmpty();
    }

    /** And with the number used by another transaction: also closed, unless nobody can show it. */
    @Test
    void twoNodesThatShowWhoUsedTheNumber_closeAnUnpaidOrder_whateverTheThirdSays() {
        stellar.useNextSequence(BUYER);
        List<String> wrong = new ArrayList<>();
        for (List<State> states : everyCombination()) {
            ChainVerdict verdict = verdictWith(states);
            if (verdict == ChainVerdict.CONFIRMED || verdict == ChainVerdict.FAILED_ON_CHAIN
                    || (!verdict.isUnpaidForGood() && count(states, State.HEALTHY::equals) >= 2)) {
                wrong.add(states + " -> " + verdict);
            }
        }
        assertThat(wrong).isEmpty();
    }

    private ChainVerdict verdictWith(List<State> states) {
        forgetCooldowns();
        for (int i = 0; i < states.size(); i++) {
            put(i, states.get(i));
        }
        return verify(minutesAgo(10));
    }

    // ── submission ──────────────────────────────────────────────

    private static Transaction signed(KeyPair buyer, long sequence) {
        Transaction tx = new TransactionBuilder(new Account(buyer.getAccountId(), sequence),
                new Network(FakeStellarNetwork.PASSPHRASE))
                .setBaseFee(100).setTimeout(300).addMemo(Memo.text("TOTAL: 1 XLM"))
                .addOperation(PaymentOperation.builder().destination(KeyPair.random().getAccountId())
                        .asset(Asset.createNativeAsset()).amount(new BigDecimal("1.0000000")).build())
                .build();
        tx.sign(buyer);
        return tx;
    }

    @ParameterizedTest
    @EnumSource(SubmitMode.class)
    void onlyTheNetworkItselfRejects(SubmitMode mode) {
        stellar.onSubmit(mode);

        SubmissionOutcome expected = switch (mode) {
            case APPLY -> SubmissionOutcome.SUBMITTED;
            case FAIL_ON_LEDGER, REFUSE -> SubmissionOutcome.REJECTED;
            case APPLY_THEN_TIMEOUT, QUEUE_THEN_TIMEOUT, FORBIDDEN_BY_GATEWAY -> SubmissionOutcome.UNKNOWN;
        };
        assertThat(service.submitTransaction(signed(KeyPair.random(), 1_000L))).isEqualTo(expected);
    }

    // ── mutual exclusion ────────────────────────────────────────

    @Test
    void transactionsExcludeEachOther_onlyWithTheSameAccountAndSequence() {
        KeyPair buyer = KeyPair.random();
        String first = signed(buyer, 7).toEnvelopeXdrBase64();

        assertThat(service.areMutuallyExclusive(first, signed(buyer, 7).toEnvelopeXdrBase64())).isTrue();
        assertThat(service.areMutuallyExclusive(first, signed(buyer, 8).toEnvelopeXdrBase64())).isFalse();
        assertThat(service.areMutuallyExclusive(first, signed(KeyPair.random(), 7).toEnvelopeXdrBase64())).isFalse();
        assertThat(service.areMutuallyExclusive(null, first)).isFalse();
        assertThat(service.areMutuallyExclusive(first, "not an xdr")).isFalse();
    }
}
