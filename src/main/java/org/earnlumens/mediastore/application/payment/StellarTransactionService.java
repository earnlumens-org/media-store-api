package org.earnlumens.mediastore.application.payment;

import org.earnlumens.mediastore.application.payment.AbsenceEvidence.Evidence;
import org.earnlumens.mediastore.domain.media.model.Order;
import org.earnlumens.mediastore.domain.media.model.PaymentSplit;
import org.earnlumens.mediastore.infrastructure.config.StellarConfig;
import org.earnlumens.mediastore.infrastructure.stellar.HorizonServerPool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.stellar.sdk.*;
import org.stellar.sdk.exception.AccountNotFoundException;
import org.stellar.sdk.exception.BadRequestException;
import org.stellar.sdk.operations.Operation;
import org.stellar.sdk.operations.PaymentOperation;
import org.stellar.sdk.responses.FeeStatsResponse;
import org.stellar.sdk.responses.Problem;
import org.stellar.sdk.responses.TransactionResponse;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Builds, hashes and submits Stellar XLM payment transactions.
 *
 * Design invariants:
 *   - All amounts use 7 decimal places (Stellar's max precision for XLM).
 *   - Transactions contain one payment operation per split recipient.
 *   - MEMO_TEXT carries "TOTAL: X.XX XLM" for UX clarity.
 *   - TimeBounds enforce expiration; backend never submits an expired tx.
 */
@Service
public class StellarTransactionService {

    private static final Logger logger = LoggerFactory.getLogger(StellarTransactionService.class);
    private static final BigDecimal ONE_HUNDRED = new BigDecimal("100");

    /**
     * Maximum base fee per operation (10 000 stroops = 0.001 XLM).
     * Caps the resolved fee to protect users from extreme spikes while
     * still bidding high enough to get into a ledger under sustained
     * network-wide congestion (mass-adoption conditions, fee surges).
     * Stellar charges the market clearing price — never the max bid —
     * so this cap is a worst-case ceiling, not the usual cost
     * (0.001 XLM ≈ $0.0005 at XLM = $0.50).
     */
    private static final long MAX_BASE_FEE = 10_000L;  // 0.001 XLM per op

    /**
     * How far past an order's {@code expiresAt} a ledger must be before its
     * absence is settled. The timebounds alone would only require reaching
     * {@code expiresAt}; the margin also gives the nodes time to catch up.
     */
    public static final long SETTLEMENT_GRACE_SECONDS = 120L;

    /** Nodes that must prove, each on its own, that a transaction is absent (or all, if fewer are configured). */
    static final int ABSENCE_PROOFS = 2;

    private final StellarConfig stellarConfig;
    private final HorizonServerPool horizonPool;
    private final Network network;
    private final AbsenceEvidence absenceEvidence;

    @Autowired
    public StellarTransactionService(StellarConfig stellarConfig, HorizonServerPool horizonPool) {
        this.stellarConfig = stellarConfig;
        this.horizonPool = horizonPool;
        this.network = new Network(stellarConfig.getNetworkPassphrase());
        this.absenceEvidence = new AbsenceEvidence(horizonPool, network);
    }

    /** Package-private constructor for unit testing with a mock Server (single-node pool). */
    StellarTransactionService(StellarConfig stellarConfig, Server server) {
        this(stellarConfig, new HorizonServerPool(List.of(stellarConfig.getHorizonUrl()), url -> server));
    }

    /**
     * Builds an unsigned multi-operation XLM payment transaction.
     *
     * @param buyerWallet  the buyer's Stellar public key (source account)
     * @param totalXlm     the total price in XLM
     * @param splits       payment split list with wallet + percent
     * @param memo         MEMO text (e.g. "TOTAL: 5.00 XLM")
     * @return BuildResult containing the unsigned XDR, integrityHash, and txHash
     */
    public BuildResult buildTransaction(String buyerWallet, BigDecimal totalXlm,
                                        List<PaymentSplit> splits, String memo) {
        return buildTransaction(buyerWallet, totalXlm, splits, memo, stellarConfig.getTxTimeoutSeconds());
    }

    /** @param timeoutSeconds how long the network will accept the transaction */
    public BuildResult buildTransaction(String buyerWallet, BigDecimal totalXlm,
                                        List<PaymentSplit> splits, String memo, long timeoutSeconds) {
        try {
            // Load buyer account — fails if wallet is not funded on Stellar network.
            // Horizon may throw AccountNotFoundException (404) or BadRequestException (400)
            // depending on the network/SDK version.
            TransactionBuilderAccount sourceAccount;
            try {
                sourceAccount = horizonPool.executeRead("loadAccount", s -> s.loadAccount(buyerWallet));
            } catch (AccountNotFoundException | BadRequestException e) {
                logger.warn("Buyer wallet not found on Stellar network: {} ({})", buyerWallet, e.getClass().getSimpleName());
                throw new IllegalArgumentException("WALLET_NOT_ACTIVATED");
            }

            // Use fee_stats p90 for reliable inclusion under congestion.
            // In normal conditions Stellar charges MIN_BASE_FEE regardless of the max set here.
            long baseFee = resolveBaseFee();

            TransactionBuilder txBuilder = new TransactionBuilder(sourceAccount, network)
                    .setBaseFee(baseFee)
                    .setTimeout(timeoutSeconds)
                    .addMemo(Memo.text(memo));

            // Add one payment operation per split recipient
            for (PaymentSplit split : splits) {
                BigDecimal amount = totalXlm.multiply(split.getPercent())
                        .divide(ONE_HUNDRED, 7, RoundingMode.DOWN);

                // Skip zero amounts (shouldn't happen but safety net)
                if (amount.compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }

                txBuilder.addOperation(
                        PaymentOperation.builder()
                                .destination(split.getWallet())
                                .asset(Asset.createNativeAsset())
                                .amount(amount)
                                .build()
                );
            }

            Transaction transaction = txBuilder.build();

            // AbstractTransaction provides toEnvelopeXdrBase64() and hash()
            String unsignedXdr = transaction.toEnvelopeXdrBase64();
            String integrityHash = sha256Hex(unsignedXdr);
            String txHash = HexFormat.of().formatHex(transaction.hash());

            logger.info("Built Stellar tx: txHash={}, buyer={}, total={} XLM, ops={}",
                    txHash, buyerWallet, totalXlm.toPlainString(), splits.size());

            return new BuildResult(unsignedXdr, integrityHash, txHash);

        } catch (IllegalArgumentException e) {
            // Re-throw WALLET_NOT_ACTIVATED from the inner catch
            throw e;
        } catch (Exception e) {
            logger.error("Failed to build Stellar transaction: buyer={}, total={}", buyerWallet, totalXlm, e);
            throw new RuntimeException("Failed to build payment transaction", e);
        }
    }

    /**
     * Resolves the base fee per operation using Horizon's /fee_stats endpoint.
     * The bid is the max of:
     * <ul>
     *   <li>{@code lastLedgerBaseFee} — the actual base fee charged in the most
     *       recently closed ledger (normal conditions);</li>
     *   <li>the p90 of {@code fee_charged} over recent ledgers — what 90% of
     *       included transactions actually paid. Under sustained congestion
     *       (surge pricing / mass adoption) lastLedgerBaseFee alone lags the
     *       real clearing price and would leave the tx stuck in the queue.</li>
     * </ul>
     * plus a 10% safety buffer to absorb fee increases between XDR creation
     * and user signing/submission.
     *
     * Stellar always charges the market clearing price regardless of the max
     * fee bid, so the buffer never results in overpayment — it only ensures
     * ledger inclusion.
     *
     * Clamped between MIN_BASE_FEE (100 stroops) and MAX_BASE_FEE (10 000 stroops).
     * Falls back to the last known fee (stale-if-error), then MIN_BASE_FEE.
     *
     * <p>Cached per instance for {@value #FEE_STATS_CACHE_TTL_MS} ms: the fee
     * already carries a 10% buffer and a hard cap, and the network charges the
     * clearing price regardless of the bid, so a briefly stale fee is harmless.
     * Removes one Horizon call per payment prepare on the hot path.
     */
    private long resolveBaseFee() {
        long now = System.currentTimeMillis();
        long cached = cachedBaseFee;
        if (cached > 0 && cachedBaseFeeExpiresAtMs > now) {
            return cached;
        }
        try {
            FeeStatsResponse stats = horizonPool.executeRead("feeStats", s -> s.feeStats().execute());
            Long lastFee = stats.getLastLedgerBaseFee();
            Long p90 = (stats.getFeeCharged() != null) ? stats.getFeeCharged().getP90() : null;
            long base = Math.max(
                    (lastFee != null) ? lastFee : AbstractTransaction.MIN_BASE_FEE,
                    (p90 != null) ? p90 : 0L);
            // Add 10% safety buffer, rounding up to the next stroop
            long buffered = base + (base + 9) / 10;
            long fee = Math.min(Math.max(buffered, AbstractTransaction.MIN_BASE_FEE), MAX_BASE_FEE);
            logger.debug("Resolved base fee: lastLedgerBaseFee={}, feeChargedP90={}, +10%={}, clamped={}",
                    lastFee, p90, buffered, fee);
            cachedBaseFee = fee;
            cachedBaseFeeExpiresAtMs = now + FEE_STATS_CACHE_TTL_MS;
            return fee;
        } catch (Exception e) {
            if (cached > 0) {
                logger.warn("Failed to fetch fee_stats, reusing last known base fee {}", cached, e);
                return cached;
            }
            logger.warn("Failed to fetch fee_stats, falling back to MIN_BASE_FEE", e);
            return AbstractTransaction.MIN_BASE_FEE;
        }
    }

    /** TTL for the cached fee_stats result (per instance). */
    private static final long FEE_STATS_CACHE_TTL_MS = 30_000L;
    private volatile long cachedBaseFee = -1L;
    private volatile long cachedBaseFeeExpiresAtMs = 0L;

    /**
     * Checks whether a Stellar account exists (is funded/activated) on the
     * configured network. Used at registration time — when a creator, tenant
     * or franchise sets a payout wallet — so that every wallet that can ever
     * appear as a payment destination is known to be active, and payments
     * never fail later with {@code op_no_destination}.
     *
     * Fail-open by design (MYCELIUM-RESILIENCE.md N7, D-06): if Horizon is
     * unreachable or returns an unexpected error, this returns {@code true}
     * so that a Horizon outage never blocks creators from publishing nor
     * buyers from purchasing. The payment flow itself still confirms on-chain
     * results, so a false positive here can only delay the first sale, never
     * lose funds: a dead destination fails on-chain with
     * {@code op_no_destination}, the order ends {@code FAILED} and nothing is
     * charged. Every fail-open resolution is counted and logged with the
     * {@code HORIZON_FAIL_OPEN} marker; a burst escalates to
     * {@code HORIZON_FAIL_OPEN_BURST} at ERROR (outage signal).
     */
    public boolean isAccountActive(String publicKey) {
        return checkAccountActivation(publicKey) != ActivationCheck.INACTIVE;
    }

    /** Outcome of a Horizon activation lookup; {@code UNKNOWN_FAIL_OPEN} is treated as active. */
    enum ActivationCheck { ACTIVE, INACTIVE, UNKNOWN_FAIL_OPEN }

    ActivationCheck checkAccountActivation(String publicKey) {
        try {
            horizonPool.executeRead("loadAccount", s -> s.loadAccount(publicKey));
            return ActivationCheck.ACTIVE;
        } catch (AccountNotFoundException | BadRequestException e) {
            logger.info("Stellar account not active: {} ({})", publicKey, e.getClass().getSimpleName());
            return ActivationCheck.INACTIVE;
        } catch (Exception e) {
            long now = System.currentTimeMillis();
            boolean burst = failOpenMonitor.record(now);
            logger.warn("HORIZON_FAIL_OPEN could not verify Stellar account activation for {} — failing open "
                            + "(total={}, lastWindow={})",
                    publicKey, failOpenMonitor.total(), failOpenMonitor.inWindow(now), e);
            if (burst) {
                logger.error("HORIZON_FAIL_OPEN_BURST {} activation checks failed open within {} min — "
                                + "Horizon outage suspected; purchases continue, dead destinations fail on-chain without charge",
                        failOpenMonitor.inWindow(now), FailOpenMonitor.WINDOW_MS / 60_000L);
            }
            return ActivationCheck.UNKNOWN_FAIL_OPEN;
        }
    }

    private final FailOpenMonitor failOpenMonitor = new FailOpenMonitor();

    /** Lifetime count of activation checks resolved in fail-open mode (N7 metric). */
    public long failOpenCount() {
        return failOpenMonitor.total();
    }

    /**
     * N7 fail-open metric: lifetime counter plus a sliding window used to emit
     * a single {@code HORIZON_FAIL_OPEN_BURST} alert per window once
     * {@value #BURST_THRESHOLD} fail-opens accumulate within
     * {@value #WINDOW_MS} ms. No external metrics backend is wired in this
     * service, so the log markers are the alerting surface (Cloud Logging
     * log-based metric / alert on {@code HORIZON_FAIL_OPEN_BURST}).
     */
    static final class FailOpenMonitor {
        static final int BURST_THRESHOLD = 3;
        static final long WINDOW_MS = 5 * 60_000L;

        private final java.util.concurrent.atomic.LongAdder total = new java.util.concurrent.atomic.LongAdder();
        private final java.util.ArrayDeque<Long> recent = new java.util.ArrayDeque<>();
        /** Epoch millis of the last burst alert; -1 = never (avoids Long.MIN_VALUE subtraction overflow). */
        private long burstAlertedAtMs = -1L;

        /** Records one fail-open; returns true when a burst alert must be emitted now. */
        synchronized boolean record(long nowMs) {
            total.increment();
            recent.addLast(nowMs);
            evict(nowMs);
            boolean windowClear = burstAlertedAtMs < 0 || nowMs - burstAlertedAtMs >= WINDOW_MS;
            if (recent.size() >= BURST_THRESHOLD && windowClear) {
                burstAlertedAtMs = nowMs;
                return true;
            }
            return false;
        }

        long total() {
            return total.sum();
        }

        synchronized int inWindow(long nowMs) {
            evict(nowMs);
            return recent.size();
        }

        private void evict(long nowMs) {
            while (!recent.isEmpty() && recent.peekFirst() < nowMs - WINDOW_MS) {
                recent.pollFirst();
            }
        }
    }

    /**
     * TTL for cached positive activation checks (60 s — Phase 3, task 3.2 of
     * SCALABILITY-AUDIT.md, P1-4: the cache is per-instance, so the short TTL
     * bounds cross-instance divergence; the Horizon query is cheap).
     */
    private static final long ACTIVE_CACHE_TTL_MS = 60_000L;

    /** wallet → cache-entry expiry epoch millis. Positive results only. */
    private final Map<String, Long> activeAccountCache = new ConcurrentHashMap<>();

    /**
     * Same as {@link #isAccountActive(String)} but caches positive results for
     * {@value #ACTIVE_CACHE_TTL_MS} ms, so re-validating every split wallet on
     * each payment prepare adds ~0 ms on the hot path (one Horizon call per
     * wallet per minute, worst case). Negative results are never cached:
     * an account can be funded at any moment and must become sellable
     * immediately. Inherits the fail-open behaviour of isAccountActive, so a
     * Horizon outage never blocks purchases — but a fail-open verdict is
     * <b>not</b> cached either (N7): as soon as Horizon answers again the real
     * state of the wallet is used, instead of a dead destination riding a
     * 60 s "active" entry.
     */
    public boolean isAccountActiveCached(String publicKey) {
        long now = System.currentTimeMillis();
        Long expiry = activeAccountCache.get(publicKey);
        if (expiry != null && expiry > now) {
            return true;
        }
        ActivationCheck check = checkAccountActivation(publicKey);
        if (check == ActivationCheck.ACTIVE) {
            activeAccountCache.put(publicKey, now + ACTIVE_CACHE_TTL_MS);
        } else {
            activeAccountCache.remove(publicKey);
        }
        return check != ActivationCheck.INACTIVE;
    }

    /**
     * Strictly validates that a client-supplied signed XDR is byte-for-byte the
     * transaction this backend built for the given order. Nothing from the
     * client is trusted: every parameter is contrasted against the persisted order.
     *
     * Checks performed:
     * <ol>
     *   <li>The XDR parses against the configured network passphrase.</li>
     *   <li>The transaction hash equals the hash persisted at prepare time.
     *       The hash covers source account, sequence, fee, memo, time bounds and
     *       every operation — any tampering with amounts/destinations changes it.</li>
     *   <li>The envelope carries at least one signature.</li>
     *   <li>Defense in depth (explicit field checks, in case of any hash handling bug):
     *       source account == buyer wallet, MEMO_TEXT == order memo, and every
     *       operation is a native-XLM PaymentOperation whose destination/amount
     *       exactly match the split amounts recomputed from the order snapshot.</li>
     * </ol>
     *
     * @return the parsed, verified transaction ready for submission
     * @throws SecurityException if any check fails
     */
    public Transaction verifySignedXdrAgainstOrder(String signedXdr, Order order) {
        Transaction transaction;
        try {
            transaction = (Transaction) AbstractTransaction.fromEnvelopeXdr(signedXdr, network);
        } catch (Exception e) {
            throw new SecurityException("Signed XDR is not a valid transaction envelope", e);
        }

        // 1. Cryptographic identity: the hash must equal the one computed at prepare time.
        String actualHash = HexFormat.of().formatHex(transaction.hash());
        if (order.getStellarTxHash() == null || !actualHash.equalsIgnoreCase(order.getStellarTxHash())) {
            throw new SecurityException("Signed XDR does not match the prepared transaction (hash mismatch)");
        }

        // 2. Must actually be signed.
        if (transaction.getSignatures() == null || transaction.getSignatures().isEmpty()) {
            throw new SecurityException("Transaction envelope carries no signatures");
        }

        // 3. Explicit field-level checks (defense in depth).
        if (!transaction.getSourceAccount().equals(order.getBuyerWallet())) {
            throw new SecurityException("Transaction source account does not match the order's buyer wallet");
        }
        if (!(transaction.getMemo() instanceof MemoText memoText)
                || !memoText.getText().toString().equals(order.getMemo())) {
            throw new SecurityException("Transaction memo does not match the order");
        }

        Map<String, BigDecimal> expected = expectedPaymentsByDestination(order);
        Map<String, BigDecimal> actual = new HashMap<>();
        for (Operation op : transaction.getOperations()) {
            if (!(op instanceof PaymentOperation payment)) {
                throw new SecurityException("Transaction contains a non-payment operation");
            }
            if (!(payment.getAsset() instanceof AssetTypeNative)) {
                throw new SecurityException("Transaction contains a non-native (non-XLM) asset");
            }
            actual.merge(payment.getDestination(), payment.getAmount(), BigDecimal::add);
        }
        if (actual.size() != expected.size()) {
            throw new SecurityException("Unexpected number of payment destinations in transaction");
        }
        for (Map.Entry<String, BigDecimal> e : expected.entrySet()) {
            BigDecimal actualAmount = actual.get(e.getKey());
            if (actualAmount == null || actualAmount.compareTo(e.getValue()) != 0) {
                throw new SecurityException("Payment amount/destination mismatch against order splits");
            }
        }

        return transaction;
    }

    /**
     * Recomputes the exact per-destination amounts from the order's persisted
     * split snapshot, using the same rounding as {@link #buildTransaction}.
     */
    private Map<String, BigDecimal> expectedPaymentsByDestination(Order order) {
        Map<String, BigDecimal> expected = new HashMap<>();
        for (PaymentSplit split : order.getPaymentSplits()) {
            BigDecimal amount = order.getAmountXlm().multiply(split.getPercent())
                    .divide(ONE_HUNDRED, 7, RoundingMode.DOWN);
            if (amount.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            expected.merge(split.getWallet(), amount, BigDecimal::add);
        }
        return expected;
    }

    /**
     * Submits a verified, signed transaction to the Stellar network via Horizon.
     *
     * @param transaction a transaction already verified with {@link #verifySignedXdrAgainstOrder}
     * @return classified submission outcome — never trusts an ambiguous response as success
     */
    public SubmissionOutcome submitTransaction(Transaction transaction) {
        String expectedHash = HexFormat.of().formatHex(transaction.hash());
        // ONE node, ONE attempt — never fail a submit over to another node:
        // if the first attempt actually landed, a re-submit surfaces tx_bad_seq
        // and would misclassify a successful payment as REJECTED. Ambiguous
        // outcomes are resolved by verifyTransactionOnChain (reads, which DO
        // rotate) and the reconciliation watchdog.
        Server submitServer = horizonPool.submitServer();
        try {
            TransactionResponse response = submitServer.submitTransaction(transaction);

            if (Boolean.TRUE.equals(response.getSuccessful())) {
                logger.info("Stellar tx submitted successfully: hash={}", response.getHash());
                return SubmissionOutcome.SUBMITTED;
            }
            if (response.getSuccessful() == null) {
                logger.warn("Stellar tx submission answered without a result (will verify on-chain): hash={}",
                        expectedHash);
                return SubmissionOutcome.UNKNOWN;
            }
            String resultXdr = response.getResultXdr() != null ? response.getResultXdr() : "unknown";
            logger.error("Stellar tx submission rejected: hash={}, resultXdr={}", expectedHash, resultXdr);
            return SubmissionOutcome.REJECTED;
        } catch (Exception e) {
            String networkResult = networkResult(e);
            if (networkResult != null) {
                // The network itself refused the tx (e.g. tx_bad_seq, tx_bad_auth).
                logger.error("Stellar tx rejected by the network: hash={}, result={}", expectedHash, networkResult);
                return SubmissionOutcome.REJECTED;
            }
            // Timeout / 504 / network error, or a 4xx that carries no verdict of
            // the network (credentials, quota, proxy): the tx MAY be on-chain.
            // The caller must resolve via verifyTransactionOnChain before failing the order.
            // Rotate future submits away from this node during its cooldown.
            horizonPool.reportSubmitFailure(submitServer, e);
            logger.warn("Stellar tx submission outcome unknown (will verify on-chain): hash={}", expectedHash, e);
            return SubmissionOutcome.UNKNOWN;
        }
    }

    /** The network's own result (transaction and operation codes) carried by a Horizon 4xx, or null if none. */
    private static String networkResult(Exception e) {
        if (!(e instanceof BadRequestException rejection)) {
            return null;
        }
        Problem problem = rejection.getProblem();
        if (problem == null || problem.getExtras() == null || problem.getExtras().getResultCodes() == null) {
            return null;
        }
        Problem.Extras.ResultCodes codes = problem.getExtras().getResultCodes();
        return codes.getTransactionResultCode() == null
                ? null
                : codes.getTransactionResultCode() + " " + codes.getOperationsResultCodes();
    }

    /**
     * Server-side source of truth: asks Horizon for the exact transaction of an
     * order and says what is <b>known</b> about it. "Could not tell" is an
     * answer of its own and never a "no" (PCI-01): an order may be closed as
     * unpaid only on {@link ChainVerdict#FAILED_ON_CHAIN} or a proven absence,
     * and completed only on {@link ChainVerdict#CONFIRMED}. No client data is
     * involved.
     *
     * <p>Absence is proven, not presumed, and the proof is not that a node lacks
     * the tx: it is what the node affirms about the sequence number the tx needed
     * ({@link AbsenceEvidence}). It takes {@link #ABSENCE_PROOFS} nodes that
     * affirm it, that no node has the tx, including the ones in cooldown, and that
     * none contradicts them: a single node that saw the number used, and cannot say
     * by what, overrules any that report it unused. Whether <b>every</b> node
     * affirmed it is part of the answer: closing an order can be undone, charging
     * the buyer again cannot.
     */
    public ChainVerdict verifyTransactionOnChain(String txHash, Order order) {
        if (txHash == null) {
            // Nothing to look up, and nothing was submitted: verifySignedXdrAgainstOrder
            // refuses an order without a hash. Its lock is respected while the window lasts.
            return order.getExpiresAt() == null || !Instant.now().isBefore(settledAt(order))
                    ? ChainVerdict.NEVER_LANDED : ChainVerdict.UNDETERMINED;
        }
        Optional<Transaction> prepared = preparedIfWindowIsOver(txHash, order);
        int requiredProofs = Math.min(ABSENCE_PROOFS, horizonPool.size());
        Map<Evidence, Integer> said = new EnumMap<>(Evidence.class);
        boolean[] answered = {false};
        boolean[] incoherent = {false};
        Optional<ChainVerdict> found = horizonPool.firstConclusive("getTransaction", node -> {
            TransactionResponse tx = findTransaction(node, txHash);
            if (tx == null && prepared.isPresent()) {
                Evidence evidence = absenceEvidence.from(node, prepared.get(), settledAt(order));
                said.merge(evidence, 1, Integer::sum);
                if (evidence == Evidence.USED_BY_UNKNOWN) {
                    // The first answer may predate the ingestion of the tx's ledger. What
                    // the node said counts even if it cannot be asked again.
                    tx = findTransaction(node, txHash);
                }
            }
            answered[0] = true;
            if (tx == null) {
                return Optional.empty();
            }
            Optional<ChainVerdict> verdict = classify(tx, txHash, order);
            incoherent[0] |= verdict.isEmpty();
            return verdict;
        }, () -> proofsOfAbsence(said) >= requiredProofs);

        ChainVerdict verdict;
        if (found.isPresent()) {
            verdict = found.get();
        } else if (proofsOfAbsence(said) >= requiredProofs && !incoherent[0]) {
            verdict = proofsOfAbsence(said) == horizonPool.size()
                    ? ChainVerdict.NEVER_LANDED : ChainVerdict.NEVER_LANDED_NOT_UNANIMOUS;
        } else {
            verdict = answered[0] ? ChainVerdict.UNDETERMINED : ChainVerdict.UNREADABLE;
        }
        if (verdict == ChainVerdict.UNREADABLE) {
            logger.warn("On-chain verification: no Horizon node could answer, nothing is assumed: hash={}", txHash);
        } else {
            logger.info("On-chain verification: hash={}, verdict={}", txHash, verdict);
        }
        return verdict;
    }

    /**
     * @return the transaction, or null if this node states it does not have it
     * @throws RuntimeException if the node gave no usable answer
     */
    private static TransactionResponse findTransaction(Server node, String txHash) {
        try {
            TransactionResponse tx = node.transactions().transaction(txHash);
            if (tx == null) {
                throw new IllegalStateException("Horizon answered without a transaction");
            }
            return tx;
        } catch (BadRequestException e) {
            // Only Horizon's own "not found" says the tx is absent. A 404 from a
            // proxy or a provider gateway does not carry Horizon's problem type.
            Problem problem = e.getProblem();
            if (Integer.valueOf(404).equals(e.getCode()) && problem != null
                    && problem.getType() != null && problem.getType().endsWith("/not_found")) {
                return null;
            }
            throw e;
        }
    }

    /** What an existing transaction says about the order; empty if the answer is not coherent. */
    private static Optional<ChainVerdict> classify(TransactionResponse tx, String txHash, Order order) {
        boolean hashMatches = AbsenceEvidence.isSame(tx, txHash);
        boolean inLedger = tx.getLedger() != null && tx.getLedger() > 0;
        boolean sourceMatches = order.getBuyerWallet() != null
                && order.getBuyerWallet().equals(tx.getSourceAccount());
        if (!hashMatches || !inLedger || !sourceMatches || tx.getSuccessful() == null) {
            // The hash covers every field, so this is a malformed answer, not a payment that failed.
            logger.error("On-chain verification got an incoherent answer: hash={}, successful={}, hashMatches={}, "
                    + "inLedger={}, sourceMatches={}", txHash, tx.getSuccessful(), hashMatches, inLedger, sourceMatches);
            return Optional.empty();
        }
        return Optional.of(tx.getSuccessful() ? ChainVerdict.CONFIRMED : ChainVerdict.FAILED_ON_CHAIN);
    }

    /** When a ledger closed late enough to settle the order: see {@link #SETTLEMENT_GRACE_SECONDS}. */
    private static Instant settledAt(Order order) {
        return order.getExpiresAt().toInstant(ZoneOffset.UTC).plusSeconds(SETTLEMENT_GRACE_SECONDS);
    }

    /**
     * The transaction of the order as it was prepared, once no ledger can apply
     * it any more; empty while it still could be, or if it cannot be told.
     */
    private Optional<Transaction> preparedIfWindowIsOver(String txHash, Order order) {
        if (order.getExpiresAt() == null || Instant.now().isBefore(settledAt(order))) {
            return Optional.empty();
        }
        try {
            Transaction prepared = (Transaction) AbstractTransaction.fromEnvelopeXdr(order.getUnsignedXdr(), network);
            if (txHash.equalsIgnoreCase(HexFormat.of().formatHex(prepared.hash()))) {
                return Optional.of(prepared);
            }
            logger.error("On-chain verification: the prepared transaction is not the one of the order: hash={}", txHash);
        } catch (RuntimeException e) {
            logger.error("On-chain verification: the prepared transaction cannot be read: hash={}: {}",
                    txHash, e.toString());
        }
        return Optional.empty();
    }

    private static int proofsOfAbsence(Map<Evidence, Integer> said) {
        return said.getOrDefault(Evidence.USED_BY_ANOTHER, 0)
                + (said.containsKey(Evidence.USED_BY_UNKNOWN) ? 0 : said.getOrDefault(Evidence.NUMBER_UNUSED, 0));
    }

    /**
     * Whether at most one of two prepared transactions can ever be applied: the
     * Stellar protocol consumes a sequence number once, so two transactions of
     * the same account with the same sequence number exclude each other.
     */
    public boolean areMutuallyExclusive(String unsignedXdr, String otherUnsignedXdr) {
        if (unsignedXdr == null || otherUnsignedXdr == null) {
            return false;
        }
        try {
            Transaction a = (Transaction) AbstractTransaction.fromEnvelopeXdr(unsignedXdr, network);
            Transaction b = (Transaction) AbstractTransaction.fromEnvelopeXdr(otherUnsignedXdr, network);
            return a.getSourceAccount().equals(b.getSourceAccount())
                    && a.getSequenceNumber() == b.getSequenceNumber();
        } catch (RuntimeException e) {
            logger.warn("Could not compare prepared transactions, treating them as independent: {}", e.toString());
            return false;
        }
    }

    /** What the chain is known to say about an order's transaction. */
    public enum ChainVerdict {
        /** Applied successfully and matches the order: the payment was made. Final. */
        CONFIRMED,
        /** Included in a ledger but failed: it moved no money and cannot be applied again. Final. */
        FAILED_ON_CHAIN,
        /** Every node affirms that no ledger has it nor will. Closes the order, and is checked again later. */
        NEVER_LANDED,
        /**
         * Enough nodes affirm it to close the order, but another could not be asked or could not tell: until the
         * closing is final, a new payment has to exclude this one.
         */
        NEVER_LANDED_NOT_UNANIMOUS,
        /** Not visible, but its absence is not proven (window open, nodes behind, or not agreeing). */
        UNDETERMINED,
        /** No node gave a usable answer: nothing is known. */
        UNREADABLE;

        /** True only when it is established that this transaction did not and will not pay. */
        public boolean isUnpaidForGood() {
            return this == FAILED_ON_CHAIN || this == NEVER_LANDED || this == NEVER_LANDED_NOT_UNANIMOUS;
        }
    }

    /** Classified result of a Horizon submission attempt. */
    public enum SubmissionOutcome {
        /** Horizon accepted the tx and reported successful=true (still re-verified on-chain). */
        SUBMITTED,
        /** The network refused the tx, with a result code of its own. */
        REJECTED,
        /** Outcome ambiguous (timeout); must be resolved by on-chain lookup. */
        UNKNOWN
    }

    /**
     * Computes SHA-256 hex digest of the given input string.
     */
    public static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 not available", e);
        }
    }

    /**
     * Result of building a transaction.
     */
    public record BuildResult(String unsignedXdr, String integrityHash, String txHash) {}
}
