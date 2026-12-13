package org.earnlumens.mediastore.infrastructure.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.earnlumens.mediastore.infrastructure.counter.DistributedCounter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * IP-based rate limiting filter that runs before all other filters.
 * Uses a fixed-window counter per IP per route tier with automatic cleanup.
 *
 * <p>Tiers (requests per minute):
 * <ul>
 *   <li><b>AUTH</b>  – /api/auth/**:         10/min  (brute-force protection)</li>
 *   <li><b>ENTRIES</b> – /api/entries/**:     10/min  (anti-bot entry spam)</li>
 *   <li><b>UPLOAD</b> – /api/uploads/**:      30/min  (presigned URL spam)</li>
 *   <li><b>WAITLIST</b> – /api/waitlist/**:   10/min  (spam protection)</li>
 *   <li><b>INTERNAL</b> – /api/internal/**:  300/min  (worker callbacks)</li>
 *   <li><b>STREAM_TOKEN</b> – /api/media/stream-tokens/**: 30/min (remote-playback tokens)</li>
 *   <li><b>EDGE_PROBE</b> – moderation probe of the CDN worker: 300/min (see below)</li>
 *   <li><b>SEARCH</b> – /public/search/**:    40/min  (search + autocomplete)</li>
 *   <li><b>PUBLIC</b> – /public/**:          200/min  (feed browsing)</li>
 *   <li><b>DEFAULT</b> – everything else:    120/min  (general API)</li>
 * </ul>
 *
 * <p>IP is extracted Cloudflare-aware: CF-Connecting-IP → X-Forwarded-For → remoteAddr.
 * Expired windows are cleaned up lazily every 2 minutes.
 *
 * <p><b>EDGE_PROBE.</b> The CDN worker asks {@code /api/media/entitlements/{id}}
 * anonymously to learn whether an entry is under a moderation block, and it
 * serves nothing while it has no answer. That probe arrives with the viewer's
 * IP, so in the DEFAULT tier a viewer's own API traffic could starve it. A
 * request is metered in this tier only when it carries the probe marker
 * <i>and</i> the edge secret; the marker alone changes nothing.
 *
 * <p><b>Horizontal scaling (Phase 3, task 3.1 — P0-5):</b> the AUTH tier is
 * enforced through a {@link DistributedCounter} shared by every instance, so
 * the brute-force limit stays 10/min/IP regardless of how many Cloud Run
 * instances are serving — and it is <b>fail-closed</b>: if the counter backend
 * is unreachable the login attempt is rejected, never silently unmetered.
 * All other tiers are DoS mitigations where a per-instance window is an
 * acceptable approximation; they intentionally stay in-memory (zero added
 * latency, no extra writes — see Decision 2.4 of SCALABILITY-AUDIT.md).
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1) // right after TenantFilter
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Logger logger = LoggerFactory.getLogger(RateLimitFilter.class);

    // ── Rate limit tiers ──────────────────────────────────────────
    private enum Tier {
        AUTH(10),
        ENTRIES(60),
        UPLOAD(30),
        WAITLIST(10),
        INTERNAL(300),
        STREAM_TOKEN(30),
        EDGE_PROBE(300),
        SEARCH(40),
        PUBLIC_API(200),
        DEFAULT(120);

        final int maxPerMinute;
        Tier(int maxPerMinute) { this.maxPerMinute = maxPerMinute; }
    }

    // ── Counter storage ───────────────────────────────────────────

    /** Key: "ip:tier:minuteBucket" → counter */
    private final ConcurrentHashMap<String, WindowCounter> counters = new ConcurrentHashMap<>();
    private final AtomicLong lastCleanup = new AtomicLong(System.currentTimeMillis());
    private static final long CLEANUP_INTERVAL_MS = 120_000; // 2 minutes

    /** Scope name for AUTH-tier windows in the shared counter backend. */
    static final String AUTH_COUNTER_SCOPE = "auth";
    /**
     * How long the backend keeps an AUTH window document: the 1-minute window
     * plus slack for Mongo's ~60 s TTL sweep granularity.
     */
    private static final Duration AUTH_COUNTER_RETENTION = Duration.ofMinutes(2);

    /** Cross-instance counter backing the fail-closed AUTH tier. */
    private final DistributedCounter distributedCounter;

    /** Header and value the CDN worker sets on its moderation probe. */
    static final String EDGE_PROBE_HEADER = "X-Edge-Probe";
    static final String EDGE_PROBE_STREAM_GATE = "stream-gate";
    private static final String ENTITLEMENTS_PATH = "/api/media/entitlements/";
    private static final String STREAM_TOKENS_PATH = "/api/media/stream-tokens/";

    /** Edge→origin secret; empty when not configured, and then no request is a probe. */
    private final byte[] edgeAuthSecret;

    /**
     * CORS allow-list for 429 responses. Loaded from the same config as
     * {@link WebSecurityConfig#corsConfigurationSource()} so the two stay in
     * sync; defaults to the frontend URI alone if no override is set.
     */
    private final Set<String> allowedCorsOrigins;

    public RateLimitFilter(
            @Value("${mediastore.frontend.uri:}") String frontendUri,
            @Value("${mediastore.cors.allowed-origins:}") String allowedOriginsConfig,
            @Value("${mediastore.sec.edgeAuthSecret:}") String edgeAuthSecret,
            DistributedCounter distributedCounter
    ) {
        this.distributedCounter = distributedCounter;
        this.edgeAuthSecret = edgeAuthSecret == null
                ? new byte[0] : edgeAuthSecret.trim().getBytes(StandardCharsets.UTF_8);
        Set<String> origins = new HashSet<>();
        if (allowedOriginsConfig != null && !allowedOriginsConfig.isBlank()) {
            Arrays.stream(allowedOriginsConfig.split(","))
                    .map(String::strip)
                    .filter(s -> !s.isEmpty() && !s.contains("*"))
                    .forEach(origins::add);
        }
        if (frontendUri != null && !frontendUri.isBlank()) {
            origins.add(frontendUri.strip());
        }
        this.allowedCorsOrigins = Collections.unmodifiableSet(origins);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain)
            throws ServletException, IOException {

        // Skip rate limiting for the error page only. OAuth2 endpoints get
        // a higher tier (DEFAULT) but ARE rate limited — leaving them open
        // to brute-force / abuse via the callback was a finding in the
        // 2026-05 audit.
        String path = request.getRequestURI();
        if ("/error".equals(path)) {
            filterChain.doFilter(request, response);
            return;
        }

        String ip = resolveClientIp(request);
        Tier tier = isEdgeModerationProbe(request, path) ? Tier.EDGE_PROBE : classifyRequest(path);
        long minute = System.currentTimeMillis() / 60_000;

        long count;
        if (tier == Tier.AUTH) {
            // Shared across all instances; fail-closed on backend failure.
            OptionalLong shared = distributedCounter.incrementAndGet(
                    AUTH_COUNTER_SCOPE, ip, minute, AUTH_COUNTER_RETENTION);
            if (shared.isEmpty()) {
                logger.error("Auth rate-limit counter unavailable — failing closed: ip={}, path={}", ip, path);
                rejectTooManyRequests(request, response, tier, 0);
                return;
            }
            count = shared.getAsLong();
        } else {
            String key = ip + ":" + tier.name() + ":" + minute;
            WindowCounter counter = counters.computeIfAbsent(key,
                    k -> new WindowCounter(minute));
            count = counter.incrementAndGet();
        }

        // Set rate limit headers (standard draft RFC)
        response.setHeader("X-RateLimit-Limit", String.valueOf(tier.maxPerMinute));
        response.setHeader("X-RateLimit-Remaining",
                String.valueOf(Math.max(0, tier.maxPerMinute - count)));

        if (count > tier.maxPerMinute) {
            logger.warn("Rate limited: ip={}, tier={}, count={}, path={}",
                    ip, tier, count, path);
            rejectTooManyRequests(request, response, tier,
                    Math.max(0, tier.maxPerMinute - count));
            return;
        }

        // Lazy cleanup of expired windows
        cleanupIfNeeded();

        filterChain.doFilter(request, response);
    }

    // ── IP resolution (Cloudflare-aware) ──────────────────────────

    private String resolveClientIp(HttpServletRequest request) {
        // Cloudflare always sets this to the true client IP
        String cfIp = request.getHeader("CF-Connecting-IP");
        if (cfIp != null && !cfIp.isBlank()) {
            return cfIp.strip();
        }

        // Fallback for non-CF proxies: first IP in X-Forwarded-For
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            return xff.split(",")[0].strip();
        }

        return request.getRemoteAddr();
    }

    // ── Request classification ────────────────────────────────────

    private Tier classifyRequest(String path) {
        if (path.startsWith("/api/auth/"))      return Tier.AUTH;
        if (path.startsWith("/api/plan/"))      return Tier.AUTH;
        if (path.startsWith("/api/entries"))     return Tier.ENTRIES;
        if (path.startsWith("/api/uploads/"))    return Tier.UPLOAD;
        if (path.startsWith("/api/waitlist/"))   return Tier.WAITLIST;
        if (path.startsWith("/api/internal/"))   return Tier.INTERNAL;
        if (path.startsWith(STREAM_TOKENS_PATH)) return Tier.STREAM_TOKEN;
        if (path.startsWith("/public/search"))   return Tier.SEARCH;
        if (path.startsWith("/public/"))         return Tier.PUBLIC_API;
        return Tier.DEFAULT;
    }

    private boolean isEdgeModerationProbe(HttpServletRequest request, String path) {
        if (edgeAuthSecret.length == 0 || !path.startsWith(ENTITLEMENTS_PATH)) {
            return false;
        }
        if (!EDGE_PROBE_STREAM_GATE.equals(request.getHeader(EDGE_PROBE_HEADER))) {
            return false;
        }
        String provided = request.getHeader(EdgeAuthFilter.EDGE_AUTH_HEADER);
        return provided != null
                && MessageDigest.isEqual(edgeAuthSecret, provided.getBytes(StandardCharsets.UTF_8));
    }

    // ── Lazy cleanup ──────────────────────────────────────────────

    private void cleanupIfNeeded() {
        long now = System.currentTimeMillis();
        long last = lastCleanup.get();
        if (now - last < CLEANUP_INTERVAL_MS) return;
        if (!lastCleanup.compareAndSet(last, now)) return; // another thread won

        long currentMinute = now / 60_000;
        counters.entrySet().removeIf(e -> e.getValue().minute < currentMinute - 1);
    }

    // ── 429 response ──────────────────────────────────────────────

    private void rejectTooManyRequests(HttpServletRequest request,
                                       HttpServletResponse response,
                                       Tier tier,
                                       long remaining) throws IOException {
        response.setHeader("X-RateLimit-Limit", String.valueOf(tier.maxPerMinute));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(remaining));
        addCorsHeaders(request, response);
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setContentType("application/json");
        response.setHeader("Retry-After", "60");
        response.getWriter().write("{\"error\":\"Too Many Requests\"}");
    }

    // ── CORS helper for rejected responses ───────────────────────

    private void addCorsHeaders(HttpServletRequest request, HttpServletResponse response) {
        String origin = request.getHeader("Origin");
        if (origin != null && allowedCorsOrigins.contains(origin)) {
            response.setHeader("Access-Control-Allow-Origin", origin);
            response.setHeader("Access-Control-Allow-Credentials", "true");
        }
    }

    // ── Counter record ────────────────────────────────────────────

    private static class WindowCounter {
        final long minute;
        private final AtomicInteger count = new AtomicInteger(0);

        WindowCounter(long minute) {
            this.minute = minute;
        }

        int incrementAndGet() {
            return count.incrementAndGet();
        }
    }
}
