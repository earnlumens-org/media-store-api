package org.earnlumens.mediastore.web.internal;

import org.earnlumens.mediastore.application.media.DraftCleanupService;
import org.earnlumens.mediastore.application.payment.PaymentReconciliationWatchdog;
import org.earnlumens.mediastore.application.publishing.PublishingBlockScheduler;
import org.earnlumens.mediastore.domain.media.dto.response.CleanupResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

/**
 * Internal endpoint for scheduled maintenance tasks.
 * Protected by a shared secret header — intended to be called by Cloud Scheduler only.
 */
@RestController
@RequestMapping("/api/internal")
public class CleanupController {

    private static final Logger logger = LoggerFactory.getLogger(CleanupController.class);

    private final DraftCleanupService draftCleanupService;
    private final PaymentReconciliationWatchdog paymentWatchdog;
    private final PublishingBlockScheduler publishingScheduler;
    private final String cleanupSecret;

    public CleanupController(
            DraftCleanupService draftCleanupService,
            PaymentReconciliationWatchdog paymentWatchdog,
            PublishingBlockScheduler publishingScheduler,
            @Value("${mediastore.internal.cleanupSecret}") String cleanupSecret
    ) {
        this.draftCleanupService = draftCleanupService;
        this.paymentWatchdog = paymentWatchdog;
        this.publishingScheduler = publishingScheduler;
        this.cleanupSecret = cleanupSecret;
    }

    /**
     * POST /api/internal/cleanup — Delete orphaned DRAFT entries with no assets.
     * Requires header: X-Cleanup-Secret matching the configured secret.
     */
    @PostMapping("/cleanup")
    public ResponseEntity<?> cleanup(
            @RequestHeader(value = "X-Cleanup-Secret", required = false) String secret
    ) {
        if (!isAuthorized(secret)) {
            return ResponseEntity.status(403).body(Map.of("error", "Forbidden"));
        }

        CleanupResult result = draftCleanupService.cleanOrphanedDrafts();
        return ResponseEntity.ok(result);
    }

    /**
     * POST /api/internal/payments/reconcile — One cycle of what recovers and
     * delivers payments. The same work runs on timers inside the process, but the
     * service scales to zero and has no CPU between requests: without visitors
     * nothing would run, and a payment in doubt would wait for the next one. This
     * request is what makes the recovery independent of the traffic.
     */
    @PostMapping("/payments/reconcile")
    public ResponseEntity<?> reconcilePayments(
            @RequestHeader(value = "X-Cleanup-Secret", required = false) String secret
    ) {
        if (!isAuthorized(secret)) {
            return ResponseEntity.status(403).body(Map.of("error", "Forbidden"));
        }
        // The cycles themselves, not the timers' run(): the CPU this request brings may
        // wake a timer that takes the lease first and is left halfway when it ends.
        paymentWatchdog.runCycle();
        publishingScheduler.runCycle();
        return ResponseEntity.ok(Map.of("status", "done"));
    }

    private boolean isAuthorized(String secret) {
        if (secret != null && MessageDigest.isEqual(
                secret.getBytes(StandardCharsets.UTF_8), cleanupSecret.getBytes(StandardCharsets.UTF_8))) {
            return true;
        }
        logger.warn("Internal maintenance: rejected — invalid or missing X-Cleanup-Secret");
        return false;
    }
}
