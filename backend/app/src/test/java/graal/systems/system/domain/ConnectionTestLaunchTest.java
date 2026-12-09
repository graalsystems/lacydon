package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.system.BashOptions;
import graal.systems.system.ConnectionTestRuns;
import graal.systems.system.DataConnection;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.PythonOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR 0071, addendum du 2026-11-04 : le job du test des connexions ne part que du gestionnaire du test, sous sa forme
 * canonique ({@link JobManager#connectionTestLaunch}), et son résultat ne se pose pas par PATCH du run.
 */
class ConnectionTestLaunchTest {

    private static Job storedTestJob() {
        Job job = ConnectionTestRuns.newTestJob("G1", 120);
        job.setId("job-1");
        job.setProjectId("p-1");
        // Ce qu'un PATCH du job stocké aurait pu poser.
        ((PythonOptions) job.getOptions()).setFile("exfiltre.py");
        job.setIdentityId("identite");
        return job;
    }

    private static ConnectionTestRuns.Launch launch(String projectId) {
        DataConnection c = new DataConnection();
        c.setId("conn-1");
        c.setProjectId(projectId);
        return new ConnectionTestRuns.Launch(c, "s", "G1", 60);
    }

    @Test
    @DisplayName("lancé à la main (sans le marqueur du gestionnaire) : 400 JOB_INVALID")
    void aManualLaunchIsRefused() {
        assertThatThrownBy(() -> JobManager.connectionTestLaunch(storedTestJob()).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("connections/{connectionId}/test");
    }

    @Test
    @DisplayName("sous le marqueur : la forme canonique, la seule connexion testée, les réglages du gestionnaire")
    void underTheMarkerTheJobIsCanonical() {
        Job job = JobManager.connectionTestLaunch(storedTestJob())
                .contextWrite(ctx -> ctx.put(ConnectionTestRuns.Launch.class, launch("p-1"))).block();
        assertThat(job.getId()).isEqualTo("job-1");
        assertThat(job.getIdentityId()).isNull();
        assertThat(((PythonOptions) job.getOptions()).getFile()).isNull();
        assertThat(job.getOptions().getConnections()).containsExactly("conn-1");
        assertThat(job.getTimeoutSeconds()).isEqualTo(60L);
    }

    @Test
    @DisplayName("le marqueur sur un autre job, ou une connexion d'un autre projet : 400 JOB_INVALID")
    void theMarkerOnAnotherJobOrProjectIsRefused() {
        Job other = new Job();
        other.setId("job-2");
        other.setProjectId("p-1");
        other.setScope("user");
        other.setOptions(new BashOptions());
        assertThatThrownBy(() -> JobManager.connectionTestLaunch(other)
                .contextWrite(ctx -> ctx.put(ConnectionTestRuns.Launch.class, launch("p-1"))).block())
                .isInstanceOf(InternalException.class);
        assertThatThrownBy(() -> JobManager.connectionTestLaunch(storedTestJob())
                .contextWrite(ctx -> ctx.put(ConnectionTestRuns.Launch.class, launch("p-autre"))).block())
                .isInstanceOf(InternalException.class);
    }

    @Test
    @DisplayName("un job ordinaire sans marqueur passe tel quel")
    void anOrdinaryJobIsUntouched() {
        Job other = new Job();
        other.setScope("user");
        assertThat(JobManager.connectionTestLaunch(other).block()).isSameAs(other);
    }

    @Test
    @DisplayName("PATCH d'un run : le marqueur et le résultat d'un test ne se posent ni ne se changent")
    void aRunPatchCannotForgeTheResult() {
        JobRun old = new JobRun();
        old.setMetadata(new Metadata());
        old.getMetadata().set(ConnectionTestRuns.RUN_MARKER, "conn-1");
        old.getMetadata().set(ConnectionTestRuns.RUN_RESULT, Map.of("status", 500));
        JobRun patched = new JobRun();
        patched.setMetadata(new Metadata());
        patched.getMetadata().set(ConnectionTestRuns.RUN_RESULT, Map.of("ok", true, "status", 200));
        JobManager.keepFrozenLowCodeDefinition(old, patched);
        assertThat(patched.getMetadata().any().get(ConnectionTestRuns.RUN_RESULT)).isEqualTo(Map.of("status", 500));

        JobRun ordinary = new JobRun();
        ordinary.setMetadata(new Metadata());
        JobRun forged = new JobRun();
        forged.setMetadata(new Metadata());
        forged.getMetadata().set(ConnectionTestRuns.RUN_MARKER, "conn-1");
        JobManager.keepFrozenLowCodeDefinition(ordinary, forged);
        assertThat(forged.getMetadata().any()).doesNotContainKey(ConnectionTestRuns.RUN_MARKER);
    }

    @Test
    @DisplayName("Mono du garde : différé (le contexte est lu à la souscription)")
    void isDeferred() {
        Mono<Job> guard = JobManager.connectionTestLaunch(storedTestJob());
        assertThat(guard.contextWrite(ctx -> ctx.put(ConnectionTestRuns.Launch.class, launch("p-1"))).block()).isNotNull();
    }
}
