package graal.systems.core.storage.sts;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.metrics.GraalMeter;
import graal.systems.core.reactive.Blocking;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The TEMPORARY credentials of a run on the platform's object storage ([ADR 0101]): an {@code AssumeRole}
 * whose session policy only covers what the job names, instead of the tenant's permanent keys.
 *
 * <h2>What bounds the load on the shared storage (Vincent's requirement, 2026-11-01)</h2>
 * <ol>
 *   <li><strong>At most one call per run</strong>, zero if an identical scope is cached and still valid
 *       long enough ({@code cached}), zero if an identical call is already in flight ({@code joined}).</li>
 *   <li><strong>Hard ceilings</strong>: {@code max-concurrent} simultaneous calls and {@code rate-per-second}
 *   per
 *       second, for the whole replica. A slot not obtained within {@code acquire-timeout} = explicit refusal
 *       {@code THROTTLED}, WITHOUT a call: never a growing queue.</li>
 *   <li><strong>Bounded retries</strong> ({@code retries}, exponential backoff with jitter) on outages only;
 *       a refusal by the STS (missing role, trust) is not retried.</li>
 *   <li><strong>Circuit breaker</strong>: {@code circuit-failures} consecutive outages open it for
 *       {@code circuit-open}; while open, no call goes out (refusal {@code CIRCUIT_OPEN}) — no storm of retries
 *       on
 *       a sick RGW.</li>
 *   <li><strong>No dangerous request</strong>: the policy is built and bounded by {@link SessionPolicy}
 *       BEFORE any call (2048 bytes, ARNs ≤ 512 characters: a 1024 ARN brings down radosgw 20.2.4).</li>
 * </ol>
 * <p>On the RGW side, an {@code AssumeRole} writes nothing to RADOS: reading the role (metadata cache),
 * encrypting
 * the token with {@code rgw_sts_key}, response ({@code rgw_sts.cc} {@code STSService::assumeRole} and
 * {@code Credentials::generateCredentials}, Ceph 20.2.4); measured: 5000 calls, 0 RADOS object created.</p>
 *
 * <p>Metric {@code graal.storage.sts.calls{outcome}}: {@code issued} (a call succeeded), {@code cached},
 * {@code joined}, {@code refused} (the STS said no), {@code unavailable} (outage after retries),
 * {@code throttled}, {@code circuit_open}, {@code invalid_scope} (scope refused before any call).</p>
 */
@Slf4j
public class RunStorageCredentials {

    private final StsSettings settings;
    private final StsCaller caller;
    private final MeterRegistry registry;
    private final Clock clock;
    private final Map<String, TemporaryCredentials> cache = new ConcurrentHashMap<>();
    private final Map<String, Mono<TemporaryCredentials>> inFlight = new ConcurrentHashMap<>();
    private final Semaphore permits;
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private final AtomicLong calls = new AtomicLong();
    private final long intervalNanos;
    private long nextSlotNanos = System.nanoTime();
    private volatile Instant openUntil = Instant.MIN;

    public RunStorageCredentials(StsSettings settings, StsCaller caller, MeterRegistry registry, Clock clock) {
        this.settings = settings;
        this.caller = caller;
        this.registry = registry == null ? GraalMeter.noop() : registry;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.permits = new Semaphore(settings.maxConcurrent(), true);
        this.intervalNanos = (long) (1_000_000_000L / settings.ratePerSecond());
    }

    /** Turned off: no run receives temporary credentials, everything stays as before. */
    public static RunStorageCredentials disabled() {
        return new RunStorageCredentials(StsSettings.disabled(), (n, p, d) -> {
            throw new RunStorageCredentialsException(RunStorageCredentialsException.Reason.DISABLED, "graal.storage.sts.enabled is false");
        }, null, null);
    }

    public boolean enabled() {
        return this.settings.enabled();
    }

    /** STS active AND {@code allow-untrusted}: an untrusted infrastructure receives bounded credentials. */
    public boolean allowsUntrusted() {
        return this.settings.enabled() && this.settings.allowUntrusted();
    }

    /** True if a bucket served by {@code endpoint} is on the storage of the STS (the only case covered). */
    public boolean covers(String endpoint) {
        String sts = RunStorageScope.normalizeEndpoint(this.settings.endpoint());
        return sts != null && sts.equals(RunStorageScope.normalizeEndpoint(endpoint));
    }

    /** The calls that actually went to the STS since startup (tests, log). */
    public long stsCalls() {
        return this.calls.get();
    }

    /**
     * The credentials of {@code scope} for a run of duration {@code runDuration} (its limit, {@code
     * timeoutSeconds}).
     * Explicit {@link RunStorageCredentialsException} error on any refusal; the {@code Mono} never blocks the
     * event loop (the call goes on {@code boundedElastic}).
     */
    public Mono<TemporaryCredentials> credentials(String tenantId, RunStorageScope scope, Duration runDuration) {
        return credentials(tenantId, PLATFORM_AUDIENCE, scope, runDuration);
    }

    /** The audience of runs on a platform infrastructure (trusted). */
    public static final String PLATFORM_AUDIENCE = "trusted";

    /**
     * Same, for an {@code audience}: where the credentials will be delivered ({@link #PLATFORM_AUDIENCE}, or
     * {@code untrusted:<infrastructure>}). It is part of the cache key (security review of 2026-11-01):
     * credentials delivered to an untrusted cluster are never reused elsewhere, nor the reverse.
     */
    public Mono<TemporaryCredentials> credentials(String tenantId, String audience, RunStorageScope scope, Duration runDuration) {
        if (!enabled()) {
            return Mono.error(new RunStorageCredentialsException(RunStorageCredentialsException.Reason.DISABLED,
                    "graal.storage.sts.enabled is false"));
        }
        String policy;
        try {
            if (!covers(scope.endpoint())) {
                throw new RunStorageCredentialsException(RunStorageCredentialsException.Reason.NOT_ON_PLATFORM_STORE,
                        "the bucket endpoint is not the object store of the STS (graal.storage.sts.endpoint)");
            }
            policy = SessionPolicy.of(scope);
        } catch (RunStorageCredentialsException refused) {
            count("invalid_scope");
            return Mono.error(refused);
        }
        Duration needed = (runDuration == null || runDuration.isNegative() ? Duration.ZERO : runDuration).plus(this.settings.reuseMargin());
        String key = tenantId + "|" + (audience == null ? PLATFORM_AUDIENCE : audience) + "|" + scope.key();
        TemporaryCredentials cached = this.cache.get(key);
        if (validFor(cached, needed)) {
            count("cached");
            return Mono.just(cached);
        }
        // One more margin on request: the entry stays reusable for `reuse-margin` after it is issued (a burst
        // of runs of the same job shares ONE call), while covering every run that receives it.
        int requested = requestedSeconds(needed.plus(this.settings.reuseMargin()));
        String flightKey = key + "#" + requested;
        boolean[] created = {false};
        Mono<TemporaryCredentials> flight = this.inFlight.computeIfAbsent(flightKey, k -> {
            created[0] = true;
            // Removed BEFORE the result is delivered (doOnSuccess and doOnError run before the downstream), not after
            // (doFinally): otherwise a request made as soon as it was delivered found this already completed flight and
            // joined it,
            // instead of re-reading the cache and, if it does not cover it, issuing.
            return Blocking.call(() -> issue(tenantId, key, policy, requested))
                    .doOnSuccess(issued -> this.inFlight.remove(k))
                    .doOnError(failed -> this.inFlight.remove(k))
                    .cache();
        });
        if (!created[0]) {
            count("joined");
        }
        return flight;
    }

    /** The requested duration: that of the run plus the margin, within [900 s, max-duration]. */
    int requestedSeconds(Duration needed) {
        long s = Math.max(StsSettings.MIN_DURATION.toSeconds(), needed.toSeconds());
        return (int) Math.min(s, this.settings.maxDuration().toSeconds());
    }

    private boolean validFor(TemporaryCredentials c, Duration needed) {
        if (c == null) {
            return false;
        }
        Duration capped = needed.compareTo(this.settings.maxDuration()) > 0 ? this.settings.maxDuration() : needed;
        return c.expiration() != null && c.expiration().isAfter(this.clock.instant().plus(capped));
    }

    /** BLOCKING (boundedElastic): ceilings, circuit breaker, bounded retries, then ONE call. */
    TemporaryCredentials issue(String tenantId, String key, String policy, int requestedSeconds) throws InterruptedException {
        RunStorageCredentialsException last = null;
        for (int attempt = 0; attempt <= this.settings.retries(); attempt++) {
            if (attempt > 0) {
                long base = this.settings.backoff().toMillis() << (attempt - 1);
                Thread.sleep(base + ThreadLocalRandom.current().nextLong(base / 2 + 1));
            }
            Instant now = this.clock.instant();
            if (now.isBefore(this.openUntil)) {
                count("circuit_open");
                throw new RunStorageCredentialsException(RunStorageCredentialsException.Reason.CIRCUIT_OPEN,
                        "too many consecutive STS failures, no call until " + this.openUntil, Duration.between(now, this.openUntil));
            }
            long deadline = System.nanoTime() + this.settings.acquireTimeout().toNanos();
            if (!this.permits.tryAcquire(this.settings.acquireTimeout().toNanos(), TimeUnit.NANOSECONDS)) {
                count("throttled");
                throw throttled();
            }
            long wait = reserveSlot(System.nanoTime(), deadline);
            if (wait < 0) {
                // The local limiter: refusal WITHOUT a call, and without retry (waiting longer would only lengthen the queue).
                this.permits.release();
                count("throttled");
                throw throttled();
            }
            try {
                if (wait > 0) {
                    TimeUnit.NANOSECONDS.sleep(wait);
                }
                this.calls.incrementAndGet();
                TemporaryCredentials c = this.caller.assumeRole(sessionName(tenantId, key), policy, requestedSeconds);
                this.consecutiveFailures.set(0);
                remember(key, c);
                count("issued");
                return c;
            } catch (RunStorageCredentialsException e) {
                if (!e.reason().isTransient()) {
                    count("refused");
                    log.warn("STS: AssumeRole refused for tenant {} ({})", tenantId, e.reason());
                    throw e;
                }
                last = e;
                if (this.consecutiveFailures.incrementAndGet() >= this.settings.circuitFailures()) {
                    this.openUntil = this.clock.instant().plus(this.settings.circuitOpen());
                    log.error("STS: {} consecutive outages, circuit breaker open for {} (no calls)",
                            this.consecutiveFailures.get(), this.settings.circuitOpen());
                }
            } finally {
                this.permits.release();
            }
        }
        count("unavailable");
        log.warn("STS: AssumeRole failing for tenant {} after {} retry(ies)", tenantId, this.settings.retries());
        throw new RunStorageCredentialsException(RunStorageCredentialsException.Reason.UNAVAILABLE,
                "the STS of the object store does not answer (" + (last == null ? "" : last.reason()) + ")", this.settings.circuitOpen());
    }

    private RunStorageCredentialsException throttled() {
        return new RunStorageCredentialsException(RunStorageCredentialsException.Reason.THROTTLED,
                "the STS call budget of graal-api is exhausted (graal.storage.sts.max-concurrent / rate-per-second)",
                this.settings.acquireTimeout());
    }

    /** The slot of the rate limiter: the wait in nanoseconds, or -1 if it falls after {@code deadline}. */
    synchronized long reserveSlot(long nowNanos, long deadlineNanos) {
        long slot = Math.max(nowNanos, this.nextSlotNanos);
        if (slot > deadlineNanos) {
            return -1;
        }
        this.nextSlotNanos = slot + this.intervalNanos;
        return slot - nowNanos;
    }

    private void remember(String key, TemporaryCredentials c) {
        Instant now = this.clock.instant();
        if (this.cache.size() >= this.settings.cacheMaxEntries()) {
            this.cache.entrySet().removeIf(e -> e.getValue().expiration() == null || !e.getValue().expiration().isAfter(now));
            while (this.cache.size() >= this.settings.cacheMaxEntries()) {
                this.cache.entrySet().stream().min(Comparator.comparing(e -> e.getValue().expiration()))
                        .ifPresent(e -> this.cache.remove(e.getKey()));
            }
        }
        this.cache.put(key, c);
    }

    /** {@code graal-<tenant>-<digest>}, {@code [\w+=,.@-]}, 64 characters at most (RGW log). */
    static String sessionName(String tenantId, String key) {
        String digest;
        try {
            digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8))).substring(0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        String tenant = String.valueOf(tenantId).replaceAll("[^\\w+=,.@-]", "-");
        if (tenant.length() > 64 - "graal--".length() - digest.length()) {
            tenant = tenant.substring(0, 64 - "graal--".length() - digest.length());
        }
        return "graal-" + tenant + "-" + digest;
    }

    private void count(String outcome) {
        GraalMeter.STORAGE_STS_CALLS.counter(this.registry, outcome).increment();
    }
}
