package org.earnlumens.mediastore.application.payment;

import okhttp3.HttpUrl;
import okhttp3.Request;
import okhttp3.Response;
import org.earnlumens.mediastore.infrastructure.stellar.HorizonServerPool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.stellar.sdk.Network;
import org.stellar.sdk.Server;
import org.stellar.sdk.Transaction;
import org.stellar.sdk.requests.RequestBuilder;
import org.stellar.sdk.requests.TransactionsRequestBuilder;
import org.stellar.sdk.responses.TransactionResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;

/**
 * What one Horizon node can <b>state</b> about a transaction it does not have.
 *
 * <p>"Not found" is what a node says when the transaction does not exist, and
 * also when the node is behind, pruned its history or has a hole in it. So it is
 * never taken as proof. The proof is the source account: Stellar applies the
 * transactions of an account in strict sequence order, each number exactly once,
 * whether they succeed or fail. If the ledger is past the transaction's
 * timebounds and its number is still unused, or another transaction used it,
 * then it was not applied and never will be. Both are facts a node has to
 * affirm; none of them follows from data it lacks.
 */
final class AbsenceEvidence {

    private static final Logger logger = LoggerFactory.getLogger(AbsenceEvidence.class);

    /**
     * Horizon answers for an account from one database snapshot and names in this
     * header the ledger of that snapshot. It ties the sequence number to a moment
     * even when replicas of different height share a URL. Only an unused number
     * needs it: one already used stays used.
     */
    private static final String LEDGER_OF_THE_ANSWER = "Latest-Ledger";

    private static final int PAGE_SIZE = 200;
    /** Newest first, and an order is settled minutes after its window: the first page is nearly always enough. */
    private static final int MAX_PAGES = 10;

    private static final JsonMapper JSON = new JsonMapper();

    enum Evidence {
        /** The node could not establish anything. */
        NONE,
        /** In a ledger later than the timebounds, the sequence number was still unused. */
        NUMBER_UNUSED,
        /** Another transaction, which the node shows, used the sequence number. */
        USED_BY_ANOTHER,
        /** The sequence number was used, and the node does not show by what: it may be this very payment. */
        USED_BY_UNKNOWN
    }

    /** @param ledger the ledger of the answer, or null if it does not name it */
    private record AccountState(long sequence, String ledger) {}

    private final HorizonServerPool pool;
    private final Network network;

    AbsenceEvidence(HorizonServerPool pool, Network network) {
        this.pool = pool;
        this.network = network;
    }

    /**
     * @param prepared  the transaction, as it was built
     * @param settledAt the moment a ledger must have reached for the timebounds to be behind it
     */
    Evidence from(Server node, Transaction prepared, Instant settledAt) {
        String hash = HexFormat.of().formatHex(prepared.hash());
        try {
            if (!network.getNetworkPassphrase().equals(node.root().execute().getNetworkPassphrase())) {
                logger.error("On-chain verification: a Horizon node serves another network, its answer proves nothing");
                return Evidence.NONE;
            }
            AccountState account = readAccount(node, prepared.getSourceAccount());
            if (account == null || account.sequence() >= prepared.getSequenceNumber()) {
                return whoUsedTheNumber(node, prepared, hash);
            }
            if (account.ledger() == null) {
                throw new IllegalStateException("the answer does not name its ledger");
            }
            Instant closedAt = Instant.parse(node.ledgers().ledger(Long.parseLong(account.ledger())).getClosedAt());
            if (closedAt.isBefore(settledAt)) {
                logger.warn("On-chain verification: node is behind the payment window: hash={}, ledgerClosedAt={}",
                        hash, closedAt);
                return Evidence.NONE;
            }
            return Evidence.NUMBER_UNUSED;
        } catch (RuntimeException | IOException e) {
            logger.warn("On-chain verification: the node could not account for the sequence number: hash={}: {}",
                    hash, pool.redact(e.toString()));
            return Evidence.NONE;
        }
    }

    /** @return the account as the node knows it, or null if it no longer exists */
    private AccountState readAccount(Server node, String accountId) throws IOException {
        HttpUrl url = HttpUrl.get(pool.urlOf(node)).newBuilder()
                .addPathSegment("accounts").addPathSegment(accountId).build();
        try (Response response = node.getHttpClient().newCall(new Request.Builder().url(url).build()).execute()) {
            JsonNode body = JSON.readTree(response.body().string());
            if (response.code() == 404 && body.path("type").asString("").endsWith("/not_found")) {
                return null;
            }
            if (!response.isSuccessful() || !accountId.equals(body.path("account_id").asString(""))) {
                throw new IllegalStateException("unusable answer for an account: status=" + response.code());
            }
            return new AccountState(Long.parseLong(body.path("sequence").asString("")),
                    response.header(LEDGER_OF_THE_ANSWER));
        }
    }

    private static Evidence whoUsedTheNumber(Server node, Transaction prepared, String hash) {
        String account = prepared.getSourceAccount();
        String cursor = null;
        for (int page = 0; page < MAX_PAGES; page++) {
            TransactionsRequestBuilder request = node.transactions().forAccount(account)
                    .includeFailed(true) // a failed transaction uses its number too
                    .order(RequestBuilder.Order.DESC).limit(PAGE_SIZE);
            List<TransactionResponse> records = (cursor == null ? request : request.cursor(cursor)).execute().getRecords();
            for (TransactionResponse tx : records) {
                if (!account.equals(tx.getSourceAccount())) {
                    continue; // the account only took part in it
                }
                if (tx.getSourceAccountSequence() == prepared.getSequenceNumber()) {
                    return isSame(tx, hash) ? Evidence.USED_BY_UNKNOWN : Evidence.USED_BY_ANOTHER;
                }
                if (tx.getSourceAccountSequence() < prepared.getSequenceNumber()) {
                    return Evidence.USED_BY_UNKNOWN; // went past it without seeing it
                }
            }
            if (records.size() < PAGE_SIZE) {
                break;
            }
            cursor = records.getLast().getPagingToken();
        }
        return Evidence.USED_BY_UNKNOWN;
    }

    /** Whether it is that transaction, on its own or wrapped by whoever paid its fee (a fee bump). */
    static boolean isSame(TransactionResponse tx, String hash) {
        return hash.equalsIgnoreCase(tx.getHash())
                || tx.getInnerTransaction() != null && hash.equalsIgnoreCase(tx.getInnerTransaction().getHash());
    }
}
