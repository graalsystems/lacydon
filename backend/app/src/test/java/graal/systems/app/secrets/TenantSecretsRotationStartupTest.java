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
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.r2dbc.core.RowsFetchSpec;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.function.BiFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** ADR 0039: which replica seals the values again after a restart, and when. */
@ExtendWith(OutputCaptureExtension.class)
class TenantSecretsRotationStartupTest {

    /** What {@code PostgresLeaderElection} emits: the current state, then each change. */
    private final Sinks.Many<Boolean> lead = Sinks.many().replay().latest();
    /** Read once per pass: no store, so a pass does nothing else. */
    @SuppressWarnings("unchecked")
    private final ObjectProvider<TenantSecretStore> stores = mock(ObjectProvider.class);

    private final DatabaseClient database = mock(DatabaseClient.class);

    private TenantSecretsRotation rotation(boolean onStartup, LeaderElection election) {
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        if (election != null) {
            beans.registerSingleton("leader", election);
        }
        return new TenantSecretsRotation(this.database, this.stores, beans.getBeanProvider(LeaderElection.class),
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
    @DisplayName("a pass already asked by somebody: the start-up one says nothing")
    void silentWhileAnotherPassRuns(CapturedOutput output) {
        TenantSecretsRotation rotation = rotation(true, null);
        when(this.stores.getIfAvailable()).thenReturn(mock(TenantSecretStore.class));
        TenantSecretsRotation busy = holding(rotation);

        busy.rotateOnStartup();

        assertThat(output.getAll()).doesNotContain("Tenant vault rotation interrupted");
    }

    /** Starts a pass that never ends. */
    @SuppressWarnings("unchecked")
    private TenantSecretsRotation holding(TenantSecretsRotation rotation) {
        DatabaseClient.GenericExecuteSpec spec = mock(DatabaseClient.GenericExecuteSpec.class);
        RowsFetchSpec<Object> rows = mock(RowsFetchSpec.class);
        when(this.database.sql(anyString())).thenReturn(spec);
        when(spec.map(any(BiFunction.class))).thenReturn(rows);
        when(rows.all()).thenReturn(Flux.never());
        rotation.rotate().subscribe();
        return rotation;
    }

    @Test
    @DisplayName("a pass that was prepared and never run does not count as running")
    void preparingIsNotRunning() {
        TenantSecretsRotation rotation = rotation(false, null);
        rotation.rotate();

        assertThat(rotation.rotate().block().complete()).isTrue();
    }

    @Test
    @DisplayName("graal.secrets.rotation.on-startup=false: never by itself")
    void off() {
        rotation(false, election()).rotateOnStartup();
        this.lead.tryEmitNext(true);
        passes(0);
    }
}
