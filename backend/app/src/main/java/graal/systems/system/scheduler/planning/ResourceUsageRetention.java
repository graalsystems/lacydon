package graal.systems.system.scheduler.planning;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.date.InstantFactory;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.adapter.ResourceUsageRepositoryAdapter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.function.IntFunction;

/**
 * La rétention de l'usage mesuré des pods de {@code graal-run} (ADR 0053, mise à jour du 2026-10-19,
 * chantier P2) : cumul horaire, puis purge bornée des relevés fins et du cumul.
 *
 * <p>Toutes les {@code graal.usage.retention.interval} (10 min), la réplique LEADER — la même élection
 * que le relevé ({@code ResourceUsageSampler}) et l'arrêt des espaces inactifs
 * ({@link WorkspaceIdleSweeper}) — fait un passage :</p>
 * <ol>
 *   <li><strong>cumul</strong> : chaque heure CLOSE (finie depuis {@link #GRACE}, le temps qu'un relevé
 *       en retard s'écrive) qui suit la dernière heure cumulée et porte au moins un relevé fin, dans
 *       l'ordre, au plus {@link #MAX_HOURS_PER_PASS} par passage. Le cumul n'attend pas les 7 jours :
 *       une heure est cumulée dès qu'elle est close, pendant que ses relevés fins existent tous —
 *       c'est ce qui la rend exacte. L'écriture est un upsert par (locataire, périmètre, heure) :
 *       rejouer une heure (crash entre deux instructions, deux leaders pendant une bascule) la
 *       réécrit à l'identique, sans double compte ;</li>
 *   <li><strong>purge des relevés fins</strong> antérieurs à
 *       {@code min(heure(maintenant - fine), fin de la dernière heure cumulée)} : sur une frontière
 *       d'heure (aucune heure à moitié purgée), et jamais une heure que le cumul n'a pas lue — un cumul
 *       en panne arrête la purge au lieu de perdre l'usage ;</li>
 *   <li><strong>purge du cumul</strong> au-delà de {@code graal.usage.retention.hourly} (90 jours).</li>
 * </ol>
 *
 * <p>Chaque purge procède par instructions d'au plus {@code graal.usage.retention.batch-size} lignes,
 * au plus {@link #MAX_BATCHES_PER_PASS} par table et par passage : un rattrapage (premier déploiement,
 * leader longtemps absent) s'étale sur plusieurs passages au lieu de tenir un verrou long. Tout passe
 * par R2DBC, sur {@code boundedElastic} : rien ne bloque une boucle d'événements.</p>
 *
 * <p>Hors périmètre : {@code s_billing.usage} (l'usage facturable que produit {@code EventManager} à
 * la fin d'un run) n'est ni lu ni touché ici ; les factures n'en dépendent pas.</p>
 */
@Slf4j
@Service
public class ResourceUsageRetention implements SmartLifecycle {

    static final Duration HOUR = Duration.ofHours(1);
    /** Le délai après la fin d'une heure avant de la cumuler : un relevé s'écrit en moins de 90 s. */
    static final Duration GRACE = Duration.ofMinutes(5);
    /** Heures cumulées au plus par passage : un rattrapage de 7 jours prend 7 passages. */
    static final int MAX_HOURS_PER_PASS = 24;
    /** Instructions de purge au plus, par table et par passage. */
    static final int MAX_BATCHES_PER_PASS = 20;

    /** Ce qu'un passage a fait. */
    record Pass(int hoursRolledUp, long samplesPurged, long hourlyPurged) {
        static final Pass IDLE = new Pass(0, 0, 0);

        boolean idle() {
            return this.hoursRolledUp == 0 && this.samplesPurged == 0 && this.hourlyPurged == 0;
        }
    }

    private final ResourceUsageRepositoryAdapter repository;
    private final LeaderElection leadership;
    private final InstantFactory instantFactory;
    private final Duration fine;
    private final Duration hourly;
    private final Duration interval;
    private final int batchSize;
    private volatile Disposable loop;

    @Autowired
    public ResourceUsageRetention(ResourceUsageRepositoryAdapter repository, ObjectProvider<LeaderElection> leadership,
                                  InstantFactory instantFactory,
                                  @Value("${graal.usage.retention.fine:P7D}") Duration fine,
                                  @Value("${graal.usage.retention.hourly:P90D}") Duration hourly,
                                  @Value("${graal.usage.retention.interval:PT10M}") Duration interval,
                                  @Value("${graal.usage.retention.batch-size:10000}") int batchSize) {
        this(repository, leadership.getIfAvailable(() -> LeaderElection.ALWAYS), instantFactory, fine, hourly, interval, batchSize);
    }

    ResourceUsageRetention(ResourceUsageRepositoryAdapter repository, LeaderElection leadership, InstantFactory instantFactory,
                           Duration fine, Duration hourly, Duration interval, int batchSize) {
        this.repository = repository;
        this.leadership = leadership;
        this.instantFactory = instantFactory;
        this.fine = fine;
        this.hourly = hourly;
        this.interval = interval;
        this.batchSize = Math.max(1, batchSize);
    }

    static Instant floorHour(Instant instant) {
        return instant.truncatedTo(ChronoUnit.HOURS);
    }

    boolean enabled() {
        return this.interval != null && !this.interval.isZero() && !this.interval.isNegative();
    }

    /** Un passage complet : rien hors du leader, rien quand coupé. */
    Mono<Pass> pass(Instant now) {
        if (!enabled() || !this.leadership.isLeader()) {
            return Mono.just(Pass.IDLE);
        }
        Instant closed = floorHour(now.minus(GRACE));
        Instant fineCut = floorHour(now.minus(this.fine));
        Instant hourlyCut = floorHour(now.minus(this.hourly));
        return this.repository.rolledUpUntil()
                .defaultIfEmpty(Instant.EPOCH)
                .flatMap(from -> rollUp(from, closed, MAX_HOURS_PER_PASS))
                .flatMap(hours -> this.repository.rolledUpUntil()
                        // Sans aucun cumul, rien n'a été lu : on ne purge aucun relevé fin.
                        .flatMap(until -> purge(limit -> this.repository.purgeSamplesBefore(min(fineCut, until), limit), MAX_BATCHES_PER_PASS))
                        .defaultIfEmpty(0L)
                        .flatMap(samples -> purge(limit -> this.repository.purgeHourlyBefore(hourlyCut, limit), MAX_BATCHES_PER_PASS)
                                .map(purged -> new Pass(hours, samples, purged))));
    }

    /**
     * Les heures closes à partir de {@code from}, dans l'ordre, en sautant celles sans relevé : on
     * demande le premier relevé suivant plutôt que de parcourir des heures vides.
     */
    Mono<Integer> rollUp(Instant from, Instant closed, int remaining) {
        if (remaining <= 0) {
            return Mono.just(0);
        }
        return this.repository.firstSampleSince(from)
                .map(ResourceUsageRetention::floorHour)
                .filter(hour -> !hour.plus(HOUR).isAfter(closed))
                .flatMap(hour -> this.repository.rollUpHour(hour)
                        .then(rollUp(hour.plus(HOUR), closed, remaining - 1))
                        .map(n -> n + 1))
                .defaultIfEmpty(0);
    }

    /** Des instructions d'au plus {@code batchSize} lignes, jusqu'à une instruction incomplète ou {@code remaining}. */
    Mono<Long> purge(IntFunction<Mono<Long>> batch, int remaining) {
        if (remaining <= 0) {
            return Mono.just(0L);
        }
        return batch.apply(this.batchSize)
                .defaultIfEmpty(0L)
                .flatMap(removed -> removed >= this.batchSize
                        ? purge(batch, remaining - 1).map(more -> more + removed)
                        : Mono.just(removed));
    }

    private static Instant min(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    @Override
    public void start() {
        if (!enabled()) {
            log.info("rétention de l'usage : coupée (graal.usage.retention.interval=0) — relevés fins jamais cumulés ni purgés");
            return;
        }
        log.info("rétention de l'usage : relevés fins {} puis cumul horaire {}, passage toutes les {} (leader seulement)",
                this.fine, this.hourly, this.interval);
        this.loop = Flux.interval(this.interval, this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> pass(this.instantFactory.now())
                        .doOnNext(p -> {
                            if (!p.idle()) {
                                log.info("rétention de l'usage : {} heure(s) cumulée(s), {} relevé(s) fin(s) et {} ligne(s) de cumul purgés",
                                        p.hoursRolledUp(), p.samplesPurged(), p.hourlyPurged());
                            }
                        })
                        .onErrorResume(e -> {
                            log.error("rétention de l'usage : passage en échec", e);
                            return Mono.empty();
                        }), 1)
                .subscribe();
    }

    @Override
    public void stop() {
        Disposable current = this.loop;
        if (current != null) {
            current.dispose();
            this.loop = null;
        }
    }

    @Override
    public boolean isRunning() {
        return this.loop != null && !this.loop.isDisposed();
    }
}
