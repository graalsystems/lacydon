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
 * The launch guardrail set by agent policies, seen from {@code JobManager}: the deadline it imposes becomes the
 * run's (hence the {@code activeDeadlineSeconds} of the Kubernetes Job: {@code job.yaml.ftl} reads it from
 * {@code job.timeoutSeconds}), a refusal stops the launch, and without a guardrail nothing changes.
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
    @DisplayName("without a guardrail: the job's deadline does not move")
    void noGuardLeavesTheDeadlineAlone() {
        StepVerifier.create(this.jobManager.guardLaunch(this.tenant, this.job, new JobRun())).verifyComplete();
        assertThat(this.job.getTimeoutSeconds()).isEqualTo(3600L);
    }

    @Test
    @DisplayName("the deadline imposed by the guardrail becomes the run's: the Kubernetes Job is cut at 600 s, not at 3600 s")
    void theImposedDeadlineReplacesTheJobOne() {
        this.jobManager.setRunLaunchGuard((tenant, job, run) -> Mono.just(600L));
        StepVerifier.create(this.jobManager.guardLaunch(this.tenant, this.job, new JobRun())).verifyComplete();
        assertThat(this.job.getTimeoutSeconds()).isEqualTo(600L);
    }

    @Test
    @DisplayName("silent guardrail: the job's deadline remains")
    void aSilentGuardChangesNothing() {
        this.jobManager.setRunLaunchGuard((tenant, job, run) -> Mono.empty());
        StepVerifier.create(this.jobManager.guardLaunch(this.tenant, this.job, new JobRun())).verifyComplete();
        assertThat(this.job.getTimeoutSeconds()).isEqualTo(3600L);
    }

    @Test
    @DisplayName("a guardrail refusal stops the launch, with its explicit code, without touching the job")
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
