package graal.systems.system.scheduler.planning;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.port.RunRetentionManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/** Lots L3 et L4 : la purge planifiée ne tourne que sur le leader. */
class RunRetentionSweeperTest {

    private final RunRetentionManagerInputPort retention = Mockito.mock(RunRetentionManagerInputPort.class);

    @Test
    @DisplayName("leader : purge et rend le nombre de lignes ; autre réplique : rien")
    void onlyTheLeaderPurges() {
        Mockito.when(this.retention.purgeExpired()).thenReturn(Mono.just(3L));

        assertThat(new RunRetentionSweeper(this.retention, LeaderElection.ALWAYS, Duration.ofHours(1)).sweep().block()).isEqualTo(3L);

        LeaderElection follower = new LeaderElection() {
            @Override
            public boolean isLeader() {
                return false;
            }

            @Override
            public reactor.core.publisher.Flux<Boolean> leadership() {
                return reactor.core.publisher.Flux.just(false);
            }
        };
        assertThat(new RunRetentionSweeper(this.retention, follower, Duration.ofHours(1)).sweep().block()).isZero();
        Mockito.verify(this.retention, Mockito.times(1)).purgeExpired();
    }

    @Test
    @DisplayName("démarrage et arrêt du cycle de vie")
    void lifecycle() {
        RunRetentionSweeper sweeper = new RunRetentionSweeper(this.retention, LeaderElection.ALWAYS, Duration.ofHours(1));
        sweeper.start();
        assertThat(sweeper.isRunning()).isTrue();
        sweeper.stop();
        assertThat(sweeper.isRunning()).isFalse();
    }
}
