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
 * Les identifiants TEMPORAIRES d'un run sur le stockage objet de la plateforme ([ADR 0101]) : un {@code AssumeRole}
 * dont la politique de session ne couvre que ce que le job nomme, à la place des clés permanentes du locataire.
 *
 * <h2>Ce qui borne la charge sur le stockage partagé (exigence de Vincent, 2026-11-01)</h2>
 * <ol>
 *   <li><strong>Au plus un appel par run</strong>, zéro si une portée identique est en cache et encore valide
 *       assez longtemps ({@code cached}), zéro si un appel identique est déjà en vol ({@code joined}).</li>
 *   <li><strong>Plafonds durs</strong> : {@code max-concurrent} appels simultanés et {@code rate-per-second} par
 *       seconde, pour toute la réplique. Une place non obtenue en {@code acquire-timeout} = refus nommé
 *       {@code THROTTLED}, SANS appel : jamais de file qui grossit.</li>
 *   <li><strong>Reprises bornées</strong> ({@code retries}, attente exponentielle avec gigue) sur panne seulement ;
 *       un refus du STS (rôle absent, confiance) ne se reprend pas.</li>
 *   <li><strong>Disjoncteur</strong> : {@code circuit-failures} pannes consécutives l'ouvrent {@code circuit-open} ;
 *       ouvert, aucun appel ne part (refus {@code CIRCUIT_OPEN}) — pas de tempête de reprises sur un RGW malade.</li>
 *   <li><strong>Aucune requête dangereuse</strong> : la politique est bâtie et bornée par {@link SessionPolicy}
 *       AVANT tout appel (2048 octets, ARN ≤ 512 caractères : une ARN de 1024 fait tomber radosgw 20.2.4).</li>
 * </ol>
 * <p>Côté RGW, un {@code AssumeRole} n'écrit rien dans RADOS : lecture du rôle (cache de métadonnées), chiffrement
 * du jeton par {@code rgw_sts_key}, réponse ({@code rgw_sts.cc} {@code STSService::assumeRole} et
 * {@code Credentials::generateCredentials}, Ceph 20.2.4) ; mesuré : 5000 appels, 0 objet RADOS créé.</p>
 *
 * <p>Métrique {@code graal.storage.sts.calls{outcome}} : {@code issued} (un appel a abouti), {@code cached},
 * {@code joined}, {@code refused} (le STS a dit non), {@code unavailable} (panne après reprises),
 * {@code throttled}, {@code circuit_open}, {@code invalid_scope} (portée refusée avant tout appel).</p>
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

    /** Coupé : aucun run ne reçoit d'identifiants temporaires, tout reste comme avant. */
    public static RunStorageCredentials disabled() {
        return new RunStorageCredentials(StsSettings.disabled(), (n, p, d) -> {
            throw new RunStorageCredentialsException(RunStorageCredentialsException.Reason.DISABLED, "graal.storage.sts.enabled is false");
        }, null, null);
    }

    public boolean enabled() {
        return this.settings.enabled();
    }

    /** STS actif ET {@code allow-untrusted} : une infrastructure non fiable reçoit des identifiants bornés. */
    public boolean allowsUntrusted() {
        return this.settings.enabled() && this.settings.allowUntrusted();
    }

    /** Vrai si un bucket servi par {@code endpoint} est sur le stockage du STS (seul cas couvert). */
    public boolean covers(String endpoint) {
        String sts = RunStorageScope.normalizeEndpoint(this.settings.endpoint());
        return sts != null && sts.equals(RunStorageScope.normalizeEndpoint(endpoint));
    }

    /** Les appels réellement partis vers le STS depuis le démarrage (tests, journal). */
    public long stsCalls() {
        return this.calls.get();
    }

    /**
     * Les identifiants de {@code scope} pour un run de durée {@code runDuration} (sa limite, {@code timeoutSeconds}).
     * Erreur {@link RunStorageCredentialsException} nommée sur tout refus ; le {@code Mono} ne bloque jamais la
     * boucle d'événements (l'appel part sur {@code boundedElastic}).
     */
    public Mono<TemporaryCredentials> credentials(String tenantId, RunStorageScope scope, Duration runDuration) {
        return credentials(tenantId, PLATFORM_AUDIENCE, scope, runDuration);
    }

    /** L'audience des runs sur une infrastructure de la plateforme (fiable). */
    public static final String PLATFORM_AUDIENCE = "trusted";

    /**
     * Idem, pour une {@code audience} : où les identifiants seront remis ({@link #PLATFORM_AUDIENCE}, ou
     * {@code untrusted:<infrastructure>}). Elle entre dans la clé du cache (revue sécurité du 2026-11-01) : des
     * identifiants remis à un cluster non fiable ne sont jamais réutilisés ailleurs, ni l'inverse.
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
        // Une marge de plus à la demande : l'entrée reste réutilisable `reuse-margin` après son émission (une rafale
        // de runs du même job partage UN appel), tout en couvrant chaque run qui la reçoit.
        int requested = requestedSeconds(needed.plus(this.settings.reuseMargin()));
        String flightKey = key + "#" + requested;
        boolean[] created = {false};
        Mono<TemporaryCredentials> flight = this.inFlight.computeIfAbsent(flightKey, k -> {
            created[0] = true;
            // Retiré AVANT la remise du résultat (doOnSuccess et doOnError passent avant l'aval), pas après
            // (doFinally) : sinon une demande faite dès la remise retrouvait ce vol déjà abouti et s'y joignait, au
            // lieu de relire le cache et, s'il ne la couvre pas, d'émettre.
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

    /** La durée demandée : celle du run plus la marge, dans [900 s, max-duration]. */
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

    /** BLOQUANT (boundedElastic) : plafonds, disjoncteur, reprises bornées, puis UN appel. */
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
                // Le limiteur local : refus SANS appel, et sans reprise (attendre plus ne ferait que grossir la file).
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
                    log.warn("STS : AssumeRole refusé pour le locataire {} ({})", tenantId, e.reason());
                    throw e;
                }
                last = e;
                if (this.consecutiveFailures.incrementAndGet() >= this.settings.circuitFailures()) {
                    this.openUntil = this.clock.instant().plus(this.settings.circuitOpen());
                    log.error("STS : {} pannes consécutives, disjoncteur ouvert pour {} (aucun appel)",
                            this.consecutiveFailures.get(), this.settings.circuitOpen());
                }
            } finally {
                this.permits.release();
            }
        }
        count("unavailable");
        log.warn("STS : AssumeRole en panne pour le locataire {} après {} reprise(s)", tenantId, this.settings.retries());
        throw new RunStorageCredentialsException(RunStorageCredentialsException.Reason.UNAVAILABLE,
                "the STS of the object store does not answer (" + (last == null ? "" : last.reason()) + ")", this.settings.circuitOpen());
    }

    private RunStorageCredentialsException throttled() {
        return new RunStorageCredentialsException(RunStorageCredentialsException.Reason.THROTTLED,
                "the STS call budget of graal-api is exhausted (graal.storage.sts.max-concurrent / rate-per-second)",
                this.settings.acquireTimeout());
    }

    /** Le créneau du limiteur de débit : l'attente en nanosecondes, ou -1 s'il tombe après {@code deadline}. */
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

    /** {@code graal-<locataire>-<empreinte>}, {@code [\w+=,.@-]}, 64 caractères au plus (journal du RGW). */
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
