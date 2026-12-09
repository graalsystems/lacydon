package graal.systems.system.scheduler.planning;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.SystemAuthentications;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.adapter.JobSchedulerAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * Le ménage PÉRIODIQUE des objets Kubernetes orphelins, locataire par locataire (2026-11-25, dette du lot K4 de l'ADR
 * 0114). Un {@code DELETE /jobs/{id}} qui trouve une cible injoignable supprime le job quand même et NOMME au journal
 * les objets laissés (borné à 30 s par cible, {@code CleanForJobTest}) ; l'action {@code clean-tenant} les supprimait,
 * mais rien ne la lançait. Désormais, toutes les {@code interval}, la réplique LEADER — la même élection que le suivi des
 * runs (verrou consultatif PostgreSQL) — rejoue {@code JobSchedulerAdapter#cleanTarget} pour chaque locataire, sous
 * l'identité SYSTÈME du locataire : seuls les objets portant SON {@code tenant_id} et un {@code job_id} (ou un
 * {@code run_id}) que la base ne connaît plus sont supprimés ; chaque cible est bornée
 * ({@code graal.system.orphan-sweep.target-timeout}, PT60S), une cible muette est nommée et sautée, un locataire en
 * échec n'arrête pas les autres.
 *
 * <p><strong>Un run qui démarre n'est jamais visé</strong> (revue sécurité de K4, 2026-11-25, MAJEUR). Sa ligne est
 * écrite dans la MÊME transaction que ses objets ({@code JobManager#createRunForJob}) et n'est visible qu'au commit,
 * APRÈS leur création : un passage dans cette fenêtre le voyait « inconnu ». Deux gardes :</p>
 * <ul>
 *   <li>un objet plus jeune que {@code graal.system.orphan-sweep.min-age} (PT1H, plancher 15 min) est ignoré
 *       ({@code KubernetesJobSchedulerAdapter#orphanMinAge}) — l'action {@code clean-tenant} aussi ;</li>
 *   <li>un job ou un run n'est supprimé que s'il était DÉJÀ inconnu au passage précédent de ce leader (mémoire en
 *       processus, vidée quand la réplique n'est pas leader) : deux passages successifs, au moins {@code interval}
 *       d'écart.</li>
 * </ul>
 *
 * <p>{@code graal.system.orphan-sweep.interval} ({@code GRAAL_ORPHAN_SWEEP_INTERVAL}) : PT6H par défaut, {@code 0}
 * coupe le ménage (l'action {@code clean-tenant} reste).</p>
 */
@Slf4j
@Service
public class OrphanRunObjectsSweeper implements SmartLifecycle {

    private final TenantRegistryAdapter tenantRegistryAdapter;
    private final ObjectProvider<JobSchedulerAdapter> scheduler;
    private final LeaderElection leadership;
    private final Duration interval;
    private final String issuers;
    private final AtomicBoolean disabledLogged = new AtomicBoolean();
    /** Les candidats vus inconnus au passage précédent (clés de {@code KubernetesJobSchedulerAdapter#orphanKey}). */
    private final AtomicReference<Set<String>> suspects = new AtomicReference<>(Set.of());
    private volatile Disposable loop;

    @Autowired
    public OrphanRunObjectsSweeper(TenantRegistryAdapter tenantRegistryAdapter, ObjectProvider<JobSchedulerAdapter> scheduler,
                                   ObjectProvider<LeaderElection> leadership,
                                   @Value("${graal.system.orphan-sweep.interval:PT6H}") Duration interval,
                                   @Value("${keycloak.issuers:}") String issuers) {
        this(tenantRegistryAdapter, scheduler, leadership.getIfAvailable(() -> LeaderElection.ALWAYS), interval, issuers);
    }

    OrphanRunObjectsSweeper(TenantRegistryAdapter tenantRegistryAdapter, ObjectProvider<JobSchedulerAdapter> scheduler,
                            LeaderElection leadership, Duration interval, String issuers) {
        this.tenantRegistryAdapter = tenantRegistryAdapter;
        this.scheduler = scheduler;
        this.leadership = leadership;
        this.interval = interval;
        this.issuers = issuers;
    }

    boolean enabled() {
        return this.interval != null && !this.interval.isZero() && !this.interval.isNegative();
    }

    /**
     * Un passage : le nombre de locataires balayés. Rien hors du leader (et la mémoire des candidats est vidée), rien
     * quand coupé. Un candidat n'est supprimé que s'il figurait parmi ceux du passage précédent.
     */
    Mono<Long> sweep() {
        JobSchedulerAdapter adapter = this.scheduler.getIfAvailable();
        if (!enabled() || adapter == null || !this.leadership.isLeader()) {
            this.suspects.set(Set.of());
            return Mono.just(0L);
        }
        Set<String> before = this.suspects.get();
        Set<String> seen = ConcurrentHashMap.newKeySet();
        Predicate<String> confirmed = candidate -> {
            seen.add(candidate);
            return before.contains(candidate);
        };
        return this.tenantRegistryAdapter.findTenants()
                .concatMap(tenant -> SystemAuthentications.runAsSystem(adapter.cleanTarget(tenant, confirmed), tenant.getId(), this.issuers)
                        .thenReturn(tenant.getId())
                        .onErrorResume(e -> {
                            if (e instanceof FeatureDisabledException) {
                                if (this.disabledLogged.compareAndSet(false, true)) {
                                    log.info("ménage des objets orphelins : ordonnanceur Kubernetes coupé ({}), rien à faire", e.getMessage());
                                }
                            } else {
                                log.warn("ménage des objets orphelins : locataire {} non balayé — {}", tenant.getId(), e.toString());
                            }
                            return Mono.empty();
                        }))
                .count()
                .doOnNext(n -> {
                    this.suspects.set(Set.copyOf(seen));
                    log.info("ménage des objets orphelins : {} locataire(s) balayé(s), {} candidat(s) inconnu(s) gardé(s) pour le passage suivant",
                            n, seen.size());
                });
    }

    @Override
    public void start() {
        if (!enabled()) {
            log.info("ménage des objets orphelins : coupé (graal.system.orphan-sweep.interval=0) ; l'action clean-tenant reste");
            return;
        }
        log.info("ménage des objets orphelins : toutes les {} (leader seulement)", this.interval);
        this.loop = Flux.interval(this.interval, this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> sweep()
                        .onErrorResume(e -> {
                            log.error("ménage des objets orphelins : passage en échec", e);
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
