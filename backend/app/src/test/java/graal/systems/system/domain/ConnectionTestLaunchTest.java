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
 * ADR 0071, addendum of 2026-11-04: the connection test job only leaves from the test's manager, in its
 * canonical shape ({@link JobManager#connectionTestLaunch}), and its result is not set by a PATCH of the run.
 */
class ConnectionTestLaunchTest {

    private static Job storedTestJob() {
        Job job = ConnectionTestRuns.newTestJob("G1", 120);
        job.setId("job-1");
        job.setProjectId("p-1");
        // What a PATCH of the stored job could have set.
        ((PythonOptions) job.getOptions()).setFile("exfiltre.py");
        job.setIdentityId("identity");
        return job;
    }

    private static ConnectionTestRuns.Launch launch(String projectId) {
        DataConnection c = new DataConnection();
        c.setId("conn-1");
        c.setProjectId(projectId);
        return new ConnectionTestRuns.Launch(c, "s", "G1", 60);
    }

    @Test
    @DisplayName("launched by hand (without the manager's marker): 400 JOB_INVALID")
    void aManualLaunchIsRefused() {
        assertThatThrownBy(() -> JobManager.connectionTestLaunch(storedTestJob()).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("connections/{connectionId}/test");
    }

    @Test
    @DisplayName("under the marker: the canonical form, the only tested connection, the manager's settings")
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
    @DisplayName("the marker on another job, or a connection from another project: 400 JOB_INVALID")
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
                .contextWrite(ctx -> ctx.put(ConnectionTestRuns.Launch.class, launch("p-other"))).block())
                .isInstanceOf(InternalException.class);
    }

    @Test
    @DisplayName("an ordinary job without a marker passes through unchanged")
    void anOrdinaryJobIsUntouched() {
        Job other = new Job();
        other.setScope("user");
        assertThat(JobManager.connectionTestLaunch(other).block()).isSameAs(other);
    }

    @Test
    @DisplayName("PATCH of a run: the marker and the result of a test can be neither set nor changed")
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
    @DisplayName("guard Mono: deferred (the context is read at subscription)")
    void isDeferred() {
        Mono<Job> guard = JobManager.connectionTestLaunch(storedTestJob());
        assertThat(guard.contextWrite(ctx -> ctx.put(ConnectionTestRuns.Launch.class, launch("p-1"))).block()).isNotNull();
    }
}
