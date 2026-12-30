package org.earnlumens.mediastore.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.stellar.sdk.AbstractTransaction;
import org.stellar.sdk.Network;
import org.stellar.sdk.Transaction;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * A Stellar network small enough for a test: one ledger shared by several
 * Horizon nodes served over real HTTP, so the real SDK parses real responses
 * and raises its real exceptions. Each node can be made to lag, to prune its
 * history, to state something false or to fail in the ways Horizon and what sits
 * in front of it do.
 *
 * <p>It enforces the two protocol rules payments rely on: an account's sequence
 * number is consumed once, and a transaction is not applied after its timebounds.
 */
public final class FakeStellarNetwork implements AutoCloseable {

    public static final String PASSPHRASE = "Test SDF Network ; September 2015";
    private static final long FIRST_SEQUENCE = 1_000L;
    private static final long NO_ACCOUNT = -1L;
    private static final long LATEST_LEDGER = 9_000L;
    /** The last ledger of a node, or of a replica of it, that stopped following the network. */
    private static final long OLD_LEDGER = 8_000L;

    /** A transaction included in the ledger. */
    private record Applied(String hash, boolean successful, String source, long sequence, boolean payment,
                           Instant at) {}

    /** How a node answers a transaction submission. */
    public enum SubmitMode {
        /** Applies it and says so. */
        APPLY,
        /** Applies it, but the answer is a gateway timeout. */
        APPLY_THEN_TIMEOUT,
        /** Keeps it queued (see {@link #applyQueued()}) and times out. */
        QUEUE_THEN_TIMEOUT,
        /** Included in the ledger as failed: insufficient funds. Consumes the sequence number. */
        FAIL_ON_LEDGER,
        /** Refused by the network before entering a ledger. */
        REFUSE,
        /** Refused by a gateway in front of Horizon: carries no verdict of the network. */
        FORBIDDEN_BY_GATEWAY
    }

    private final Network network = new Network(PASSPHRASE);
    private final Map<String, Applied> ledger = new ConcurrentHashMap<>();
    private final Map<String, Long> sequences = new ConcurrentHashMap<>();
    private final List<Transaction> queue = new ArrayList<>();
    private final List<Node> nodes = new ArrayList<>();
    private volatile SubmitMode submitMode = SubmitMode.APPLY;

    public FakeStellarNetwork(int nodeCount) {
        for (int i = 0; i < nodeCount; i++) {
            nodes.add(new Node());
        }
    }

    public List<String> urls() {
        return nodes.stream().map(n -> "http://127.0.0.1:" + n.server.getAddress().getPort()).toList();
    }

    public Node node(int i) {
        return nodes.get(i);
    }

    public FakeStellarNetwork everyNode(java.util.function.Consumer<Node> change) {
        nodes.forEach(change);
        return this;
    }

    public void onSubmit(SubmitMode mode) {
        this.submitMode = mode;
    }

    /** Puts a prepared transaction in the ledger as applied, whoever sent it. */
    public void recordPaid(String xdr) {
        record(xdr, true);
    }

    /** Same, but included as failed: it moves no money and uses its sequence number all the same. */
    public void recordFailed(String xdr) {
        record(xdr, false);
    }

    private synchronized void record(String xdr, boolean successful) {
        Transaction tx = (Transaction) AbstractTransaction.fromEnvelopeXdr(xdr, network);
        String hash = HexFormat.of().formatHex(tx.hash());
        ledger.put(hash, new Applied(hash, successful, tx.getSourceAccount(), tx.getSequenceNumber(), true, Instant.now()));
        sequences.merge(tx.getSourceAccount(), tx.getSequenceNumber(), Math::max);
    }

    /** A payment known only by its hash, for orders made up without a transaction of their own. */
    public void recordPaidHash(String hash, String source) {
        ledger.put(hash, new Applied(hash, true, source, 0, true, Instant.now()));
    }

    /** The account already had a transaction before those of the test: the one that left its sequence number as it is. */
    public void hadATransactionBefore(String account) {
        String hash = "%064x".formatted(FIRST_SEQUENCE);
        ledger.put(hash, new Applied(hash, true, account, FIRST_SEQUENCE, false, Instant.now().minus(1, ChronoUnit.HOURS)));
    }

    /** Another transaction of the account, which pays nothing here, uses its next sequence number. */
    public void useNextSequence(String account) {
        useNextSequence(account, true, Instant.now());
    }

    public synchronized void useNextSequence(String account, boolean successful, Instant at) {
        long sequence = sequenceOf(account) + 1;
        String hash = "0f" + "%062x".formatted(ledger.size() + 1);
        ledger.put(hash, new Applied(hash, successful, account, sequence, false, at));
        sequences.put(account, sequence);
    }

    /** The account jumps past its next sequence number without any transaction using it (a BumpSequence operation). */
    public void skipSequence(String account) {
        sequences.merge(account, FIRST_SEQUENCE + 1, (current, x) -> current + 1);
    }

    /** The account no longer exists; its transactions stay in the history. */
    public void removeAccount(String account) {
        sequences.put(account, NO_ACCOUNT);
    }

    /** The queued transactions reach a ledger now. */
    public synchronized void applyQueued() {
        queue.forEach(this::apply);
        queue.clear();
    }

    /** How many payments of this account the ledger holds: what the buyer was really charged. */
    public long paymentsBy(String account) {
        return ledger.values().stream().filter(a -> a.payment() && a.successful() && a.source().equals(account)).count();
    }

    private long sequenceOf(String account) {
        return sequences.getOrDefault(account, FIRST_SEQUENCE);
    }

    /** @return null when applied, or the network's result code */
    private synchronized String apply(Transaction tx) {
        String hash = HexFormat.of().formatHex(tx.hash());
        if (ledger.containsKey(hash)) {
            return null;
        }
        if (tx.getSequenceNumber() != sequenceOf(tx.getSourceAccount()) + 1) {
            return "tx_bad_seq";
        }
        if (tx.getTimeBounds().getMaxTime().longValue() < Instant.now().getEpochSecond()) {
            return "tx_too_late";
        }
        sequences.put(tx.getSourceAccount(), tx.getSequenceNumber());
        boolean funded = submitMode != SubmitMode.FAIL_ON_LEDGER;
        ledger.put(hash, new Applied(hash, funded, tx.getSourceAccount(), tx.getSequenceNumber(), true, Instant.now()));
        return funded ? null : "tx_failed";
    }

    @Override
    public void close() {
        nodes.forEach(n -> n.server.stop(0));
    }

    /** One Horizon node. */
    public final class Node {
        private final HttpServer server;
        /** Raw answer to every request (status + body), or null to work normally. */
        private volatile Raw broken;
        private volatile Raw brokenTransactions;
        private volatile boolean dropsConnections;
        private volatile boolean hidesTransactions;
        private volatile boolean hidesPayments;
        /** Shows another transaction, made up, in the place of each payment. */
        private volatile boolean blamesAnother;
        /** Answers for the accounts as they were before any transaction of the test. */
        private volatile boolean oldAccounts;
        /** How many of the next account reads fall on a replica behind. */
        private final AtomicInteger readsFromAReplicaBehind = new AtomicInteger();
        private volatile long ledgerOfTheAnswers = LATEST_LEDGER;
        private volatile boolean namesItsLedger = true;
        private volatile Instant latestClosedAt;
        private volatile Instant oldLedgerClosedAt;
        private volatile Instant historyStart = Instant.now().minus(300, ChronoUnit.DAYS);
        private volatile String passphrase = PASSPHRASE;
        private final AtomicInteger lookups = new AtomicInteger();
        private volatile int blindLookups;
        private volatile int lastLookupAnswered = Integer.MAX_VALUE;

        private record Raw(int status, String body) {}

        private Node() {
            try {
                server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.createContext("/", this::handle);
            server.start();
        }

        public Node healthy() {
            broken = null;
            brokenTransactions = null;
            dropsConnections = false;
            hidesTransactions = false;
            hidesPayments = false;
            blamesAnother = false;
            oldAccounts = false;
            readsFromAReplicaBehind.set(0);
            ledgerOfTheAnswers = LATEST_LEDGER;
            namesItsLedger = true;
            latestClosedAt = null;
            lastLookupAnswered = Integer.MAX_VALUE;
            return this;
        }

        /** Answers everything with this status and body. */
        public Node answersEverythingWith(int status, String body) {
            broken = new Raw(status, body);
            return this;
        }

        /** Answers only transaction lookups with this status and body. */
        public Node answersLookupsWith(int status, String body) {
            brokenTransactions = new Raw(status, body);
            return this;
        }

        /** Closes the connection half way through the body. */
        public Node dropsConnections() {
            dropsConnections = true;
            return this;
        }

        /** Its ledger stopped at that moment: it has none of the later transactions, nor their effects. */
        public Node stuckSince(Instant lastLedger) {
            latestClosedAt = lastLedger;
            return answersFromAReplicaStuckSince(lastLedger);
        }

        /** The node says it is up to date, but a replica that stopped at that moment answers for everything else. */
        public Node answersFromAReplicaStuckSince(Instant lastLedger) {
            oldLedgerClosedAt = lastLedger;
            ledgerOfTheAnswers = OLD_LEDGER;
            oldAccounts = true;
            hidesTransactions = true;
            return this;
        }

        /**
         * Replicas of different height behind one URL: none shows the transactions, the next read of an account
         * falls on one that stopped at that moment, and the following ones on another that is up to date.
         */
        public Node answersTheNextAccountFromAReplicaStuckSince(Instant lastLedger) {
            oldLedgerClosedAt = lastLedger;
            hidesTransactions = true;
            readsFromAReplicaBehind.set(1);
            return this;
        }

        /** Up to date, with a hole in its history: the accounts are right, their transactions are missing. */
        public Node hidesTransactions() {
            hidesTransactions = true;
            return this;
        }

        /** Up to date and with the history of the accounts, before and after, except their payments. */
        public Node hidesPayments() {
            hidesPayments = true;
            return this;
        }

        /** Not a node that lacks something, but one that states a falsehood: no transaction of the test ever existed. */
        public Node statesThatNothingHappened() {
            oldAccounts = true;
            hidesTransactions = true;
            return this;
        }

        /** The other falsehood: the accounts are right, and it shows a transaction that never existed in the place of each payment. */
        public Node blamesAnotherTransaction() {
            hidesPayments = true;
            blamesAnother = true;
            return this;
        }

        /** What sits in front of the node drops the header that says which ledger the answer is from. */
        public Node doesNotNameItsLedger() {
            namesItsLedger = false;
            return this;
        }

        /** Has not ingested the transaction yet at its first lookup, and has it at the next. */
        public Node ingestsAfterTheFirstLookup() {
            blindLookups = lookups.get() + 1;
            return this;
        }

        /** Goes down for the transaction lookups after the next one. */
        public Node answersOnlyOneMoreLookup() {
            lastLookupAnswered = lookups.get() + 1;
            return this;
        }

        /** Keeps history only since then: earlier transactions are "not found", their effects remain. */
        public Node keepsHistorySince(Instant start) {
            historyStart = start;
            return this;
        }

        public Node servesNetwork(String otherPassphrase) {
            passphrase = otherPassphrase;
            return this;
        }

        /** Transaction lookups received. */
        public int lookups() {
            return lookups.get();
        }

        private void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean lookup = path.startsWith("/transactions/");
            if (lookup) {
                lookups.incrementAndGet();
            }
            if (dropsConnections) {
                exchange.sendResponseHeaders(200, 5_000);
                exchange.getResponseBody().write("{\"hash\":".getBytes(StandardCharsets.UTF_8));
                exchange.close();
                return;
            }
            Raw raw = broken != null ? broken : !lookup ? null
                    : lookups.get() > lastLookupAnswered ? new Raw(503, "{}") : brokenTransactions;
            if (raw != null) {
                respond(exchange, raw.status(), raw.body());
            } else if (path.equals("/") || path.isEmpty()) {
                Instant latest = latestClosedAt != null ? latestClosedAt : Instant.now();
                respond(exchange, 200, """
                        {"history_latest_ledger":%d,"history_latest_ledger_closed_at":"%s","network_passphrase":"%s"}"""
                        .formatted(LATEST_LEDGER, latest.truncatedTo(ChronoUnit.SECONDS), passphrase));
            } else if (path.startsWith("/ledgers/")) {
                long sequence = Long.parseLong(path.substring("/ledgers/".length()));
                Instant closedAt = sequence == OLD_LEDGER ? oldLedgerClosedAt : Instant.now();
                respond(exchange, 200, "{\"sequence\":%d,\"closed_at\":\"%s\"}"
                        .formatted(sequence, closedAt.truncatedTo(ChronoUnit.SECONDS)));
            } else if (lookup) {
                String hash = path.substring("/transactions/".length());
                Applied tx = lookups.get() <= blindLookups ? null : ledger.get(hash);
                if (tx == null || !shows(tx)) {
                    respond(exchange, 404, NOT_FOUND);
                } else {
                    respond(exchange, 200, transactionJson(hash, tx.successful(), tx.source()));
                }
            } else if (path.startsWith("/accounts/") && path.endsWith("/transactions")) {
                history(exchange, path.split("/")[2], exchange.getRequestURI().getQuery());
            } else if (path.startsWith("/accounts/")) {
                String id = path.substring("/accounts/".length());
                boolean behind = readsFromAReplicaBehind.getAndUpdate(n -> Math.max(0, n - 1)) > 0;
                long sequence = oldAccounts || behind ? FIRST_SEQUENCE : sequenceOf(id);
                if (namesItsLedger) {
                    exchange.getResponseHeaders().add("Latest-Ledger",
                            String.valueOf(behind ? OLD_LEDGER : ledgerOfTheAnswers));
                }
                if (sequence == NO_ACCOUNT) {
                    respond(exchange, 404, NOT_FOUND);
                } else {
                    respond(exchange, 200, "{\"id\":\"%s\",\"account_id\":\"%s\",\"sequence\":\"%d\"}"
                            .formatted(id, id, sequence));
                }
            } else if (path.equals("/transactions")) {
                submit(exchange, body);
            } else {
                respond(exchange, 200, "{\"last_ledger_base_fee\":\"100\"}"); // fee_stats
            }
        }

        private boolean shows(Applied tx) {
            return !hidesTransactions && !(hidesPayments && tx.payment()) && !tx.at().isBefore(historyStart);
        }

        /** One page of an account's transactions, newest first, as Horizon gives it: the failed ones only if asked for. */
        private void history(HttpExchange exchange, String account, String query) throws IOException {
            long before = Long.MAX_VALUE;
            int limit = 10;
            for (String parameter : query.split("&")) {
                String value = parameter.substring(parameter.indexOf('=') + 1);
                if (parameter.startsWith("cursor=")) {
                    before = Long.parseLong(value);
                } else if (parameter.startsWith("limit=")) {
                    limit = Integer.parseInt(value);
                }
            }
            long cursor = before;
            String records = ledger.values().stream()
                    .filter(tx -> tx.source().equals(account) && tx.sequence() > 0 && tx.sequence() < cursor
                            && (shows(tx) || blamesAnother))
                    .filter(tx -> tx.successful() || query.contains("include_failed=true"))
                    .sorted(Comparator.comparingLong(Applied::sequence).reversed())
                    .limit(limit)
                    .map(tx -> """
                            {"id":"%s","paging_token":"%d","hash":"%s","successful":%s,"ledger":5000,
                             "source_account":"%s","source_account_sequence":"%d"}"""
                            .formatted(shownHash(tx), tx.sequence(), shownHash(tx), tx.successful(), account, tx.sequence()))
                    .collect(Collectors.joining(","));
            respond(exchange, 200, "{\"_embedded\":{\"records\":[" + records + "]}}");
        }

        private String shownHash(Applied tx) {
            return blamesAnother && tx.payment() ? "fa".repeat(32) : tx.hash();
        }

        private void submit(HttpExchange exchange, String form) throws IOException {
            String xdr = URLDecoder.decode(form.substring(form.indexOf("tx=") + 3), StandardCharsets.UTF_8);
            Transaction tx = (Transaction) AbstractTransaction.fromEnvelopeXdr(xdr, network);
            switch (submitMode) {
                case FORBIDDEN_BY_GATEWAY -> respond(exchange, 403, "{\"message\":\"API key expired\"}");
                case REFUSE -> respond(exchange, 400, refusal("tx_insufficient_fee"));
                case QUEUE_THEN_TIMEOUT -> {
                    synchronized (FakeStellarNetwork.this) {
                        queue.add(tx);
                    }
                    respond(exchange, 504, "{\"status\":504}");
                }
                default -> {
                    String result = apply(tx);
                    if (submitMode == SubmitMode.APPLY_THEN_TIMEOUT) {
                        respond(exchange, 504, "{\"status\":504}");
                    } else if (result != null) {
                        respond(exchange, 400, refusal(result));
                    } else {
                        respond(exchange, 200, transactionJson(
                                HexFormat.of().formatHex(tx.hash()), true, tx.getSourceAccount()));
                    }
                }
            }
        }

        private void respond(HttpExchange exchange, int status, String body) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        }
    }

    /** Horizon's own answer for a transaction it does not have. */
    public static final String NOT_FOUND = """
            {"type":"https://stellar.org/horizon-errors/not_found","title":"Resource Missing","status":404}""";

    public static String transactionJson(String hash, Boolean successful, String source) {
        return "{\"id\":\"%s\",\"hash\":\"%s\",\"successful\":%s,\"ledger\":5000,\"source_account\":\"%s\"}"
                .formatted(hash, hash, successful, source);
    }

    private static String refusal(String resultCode) {
        return """
                {"type":"https://stellar.org/horizon-errors/transaction_failed","title":"Transaction Failed",
                 "status":400,"extras":{"result_codes":{"transaction":"%s"}}}""".formatted(resultCode);
    }
}
