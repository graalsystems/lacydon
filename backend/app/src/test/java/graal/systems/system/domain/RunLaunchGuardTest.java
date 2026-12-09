package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Error;
import graal.systems.core.ForbiddenException;
import graal.systems.core.Tenant;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.system.BashOptions;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.adapter.RunLaunchGuardAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le garde-fou de lancement posé par les politiques d'agent, vu de {@code JobManager} : l'échéance qu'il impose devient
 * celle du run (donc l'{@code activeDeadlineSeconds} du Job Kubernetes : {@code job.yaml.ftl} le lit dans
 * {@code job.timeoutSeconds}), un refus arrête le lancement, et sans garde-fou rien ne change.
 */
class RunLaunchGuardTest {

    private JobManager jobManager;
    private Tenant tenant;
    private Job job;

    @BeforeEach
    void before() {
        this.jobManager = new JobManager(new DefaultInstantFactory(), null, null, null, null, null,
                Collections.emptyList(), Collections.emptyList(), null, null, null, null, null, null,
                null, null, null, null, null, null, null, null);
        this.tenant = new Tenant();
        this.tenant.setId("t");
        this.job = new Job();
        this.job.setId("job");
        this.job.setOptions(new BashOptions());
        this.job.setTimeoutSeconds(3600L);
    }

    @Test
    @DisplayName("sans garde-fou : l'échéance du job ne bouge pas")
    void noGuardLeavesTheDeadlineAlone() {
        StepVerifier.create(this.jobManager.guardLaunch(this.tenant, this.job, new JobRun())).verifyComplete();
        assertThat(this.job.getTimeoutSeconds()).isEqualTo(3600L);
    }

    @Test
    @DisplayName("l'échéance imposée par le garde-fou devient celle du run : le Job Kubernetes est coupé à 600 s, pas à 3600 s")
    void theImposedDeadlineReplacesTheJobOne() {
        this.jobManager.setRunLaunchGuard((tenant, job, run) -> Mono.just(600L));
        StepVerifier.create(this.jobManager.guardLaunch(this.tenant, this.job, new JobRun())).verifyComplete();
        assertThat(this.job.getTimeoutSeconds()).isEqualTo(600L);
    }

    @Test
    @DisplayName("garde-fou muet : l'échéance du job reste")
    void aSilentGuardChangesNothing() {
        this.jobManager.setRunLaunchGuard((tenant, job, run) -> Mono.empty());
        StepVerifier.create(this.jobManager.guardLaunch(this.tenant, this.job, new JobRun())).verifyComplete();
        assertThat(this.job.getTimeoutSeconds()).isEqualTo(3600L);
    }

    @Test
    @DisplayName("un refus du garde-fou arrête le lancement, avec son code nommé, sans toucher au job")
    void aRefusalStopsTheLaunch() {
        Error error = new Error();
        error.setCode("AGENT_INSTANCE_TYPE_NOT_ALLOWED");
        error.setMessage("The policy of this agent does not allow instance type gpu");
        RunLaunchGuardAdapter refusing = (tenant, job, run) -> Mono.error(new ForbiddenException(error));
        this.jobManager.setRunLaunchGuard(refusing);
        StepVerifier.create(this.jobManager.guardLaunch(this.tenant, this.job, new JobRun()))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOf(ForbiddenException.class).hasMessageContaining("AGENT_INSTANCE_TYPE_NOT_ALLOWED"));
        assertThat(this.job.getTimeoutSeconds()).isEqualTo(3600L);
    }
}
