package graal.systems.app.secrets;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.extension.SealedValueOwner;
import graal.systems.jdbc.cluster.LeaderElection;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** ADR 0039: which replica seals the values again after a restart, and when. */
class TenantSecretsRotationStartupTest {

    /** What {@code PostgresLeaderElection} emits: the current state, then each change. */
    private final Sinks.Many<Boolean> lead = Sinks.many().replay().latest();
    /** Read once per pass: no store, so a pass does nothing else. */
    @SuppressWarnings("unchecked")
    private final ObjectProvider<TenantSecretStore> stores = mock(ObjectProvider.class);

    private TenantSecretsRotation rotation(boolean onStartup, LeaderElection election) {
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        if (election != null) {
            beans.registerSingleton("leader", election);
        }
        return new TenantSecretsRotation(mock(DatabaseClient.class), this.stores, beans.getBeanProvider(LeaderElection.class),
                beans.getBeanProvider(SealedValueOwner.class),
                beans.getBeanProvider(ServingKeysRotation.class), onStartup);
    }

    private LeaderElection election() {
        this.lead.tryEmitNext(false);
        return new LeaderElection() {
            @Override
            public boolean isLeader() {
                return false;
            }

            @Override
            public Flux<Boolean> leadership() {
                return TenantSecretsRotationStartupTest.this.lead.asFlux();
            }
        };
    }

    private void passes(int expected) {
        verify(this.stores, times(expected)).getIfAvailable();
    }

    @Test
    @DisplayName("ready while the outgoing replica still leads: the pass waits for the lead, then runs once")
    void waitsForTheLead() {
        rotation(true, election()).rotateOnStartup();
        passes(0);

        this.lead.tryEmitNext(true);
        passes(1);

        this.lead.tryEmitNext(false);
        this.lead.tryEmitNext(true);
        passes(1);
    }

    @Test
    @DisplayName("without an election, a replica is alone: at once")
    void alone() {
        rotation(true, null).rotateOnStartup();
        passes(1);
    }

    @Test
    @DisplayName("graal.secrets.rotation.on-startup=false: never by itself")
    void off() {
        rotation(false, election()).rotateOnStartup();
        this.lead.tryEmitNext(true);
        passes(0);
    }
}
