package graal.systems.jdbc.cluster;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.metrics.GraalMeter;
import io.micrometer.core.instrument.MeterRegistry;
import reactor.core.publisher.Flux;

/**
 * « Suis-je la réplique qui fait ce travail ? » — pour les tâches qui ne doivent tourner qu'UNE fois
 * dans la flotte (le suivi des runs, {@code RunEventWatcher}).
 *
 * <p>Production : {@link PostgresLeaderElection}, verrou consultatif de session PostgreSQL. Repli :
 * {@link #ALWAYS}, toujours leader, qui ne vaut que pour une réplique.</p>
 */
public interface LeaderElection {

    boolean isLeader();

    /** L'état courant à l'abonnement, puis chaque changement. */
    Flux<Boolean> leadership();

    /**
     * {@code graal.cluster.leader{name}} : 1 sur la réplique qui tient le verrou, 0 ailleurs. La somme sur
     * les répliques vaut 1 ; 0 dit « aucun leader » (le suivi des runs est arrêté), 2 dit « deux leaders »
     * (la fenêtre de {@link PostgresLeaderElection}, au plus un intervalle).
     */
    static void bindGauge(MeterRegistry registry, String name, LeaderElection election) {
        GraalMeter.CLUSTER_LEADER.gauge(registry, election, e -> e.isLeader() ? 1 : 0, name);
    }

    /** Une seule réplique, ou pas de PostgreSQL : on est toujours leader. */
    LeaderElection ALWAYS = new LeaderElection() {
        @Override
        public boolean isLeader() {
            return true;
        }

        @Override
        public Flux<Boolean> leadership() {
            return Flux.just(true).concatWith(Flux.never());
        }
    };
}
