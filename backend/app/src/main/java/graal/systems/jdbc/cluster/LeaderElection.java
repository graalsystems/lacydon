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
 * "Am I the replica that does this work?" — for tasks that must run only ONCE
 * in the fleet (run monitoring, {@code RunEventWatcher}).
 *
 * <p>Production: {@link PostgresLeaderElection}, PostgreSQL session advisory lock. Fallback:
 * {@link #ALWAYS}, always leader, which is only valid for one replica.</p>
 */
public interface LeaderElection {

    boolean isLeader();

    /** The current state on subscription, then each change. */
    Flux<Boolean> leadership();

    /**
     * {@code graal.cluster.leader{name}}: 1 on the replica that holds the lock, 0 elsewhere. The sum over
     * the replicas is 1; 0 says "no leader" (run monitoring is stopped), 2 says "two leaders"
     * (the window of {@link PostgresLeaderElection}, at most one interval).
     */
    static void bindGauge(MeterRegistry registry, String name, LeaderElection election) {
        GraalMeter.CLUSTER_LEADER.gauge(registry, election, e -> e.isLeader() ? 1 : 0, name);
    }

    /** A single replica, or no PostgreSQL: one is always the leader. */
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
