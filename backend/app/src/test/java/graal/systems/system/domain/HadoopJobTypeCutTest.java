package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 LAYER4
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.Tenant;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.system.HadoopOptions;
import graal.systems.system.Job;
import graal.systems.system.Project;
import graal.systems.system.PythonOptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Type {@code hadoop} brut coupé (2026-11-03, {@code docs/handoff/preuve-hadoop-staging-sts.md}) : création,
 * mise à jour et lancement répondent 501 {@code job-type/hadoop} — avant tout adaptateur (les dépendances
 * du gestionnaire sont nulles ici : si la garde laissait passer, le test tomberait en NPE).
 */
class HadoopJobTypeCutTest {

    private JobManager jobManager;
    private Tenant tenant;

    @BeforeEach
    void before() {
        this.jobManager = new JobManager(new DefaultInstantFactory(), null, null, null, null, null,
                Collections.emptyList(), Collections.emptyList(), null, null, null, null, null, null,
                null, null, null, null, null, null, null, null);
        this.tenant = new Tenant();
        this.tenant.setId("energie-demo");
    }

    @Test
    @DisplayName("POST d'un job hadoop : 501 job-type/hadoop")
    void createIs501() {
        StepVerifier.create(this.jobManager.createJob(this.tenant, new Project(), hadoop()))
                .verifyErrorSatisfies(HadoopJobTypeCutTest::assertCut);
    }

    @Test
    @DisplayName("PATCH d'un job hadoop stocké : 501 job-type/hadoop")
    void updateIs501() {
        StepVerifier.create(this.jobManager.updateJob(this.tenant, hadoop(), hadoop()))
                .verifyErrorSatisfies(HadoopJobTypeCutTest::assertCut);
    }

    @Test
    @DisplayName("la garde du lancement refuse le seul type hadoop")
    void launchGuard() {
        StepVerifier.create(JobManager.refuseHadoopJobType(hadoop())).verifyErrorSatisfies(HadoopJobTypeCutTest::assertCut);
        Job python = new Job();
        python.setOptions(new PythonOptions());
        StepVerifier.create(JobManager.refuseHadoopJobType(python)).verifyComplete();
        StepVerifier.create(JobManager.refuseHadoopJobType(null)).verifyComplete();
    }

    static Job hadoop() {
        HadoopOptions options = new HadoopOptions();
        options.setApplicationType("MAPREDUCE");
        options.setJobId("job_1700000000000_0001");
        options.setCommand("echo coupé");
        Job job = new Job();
        job.setId("job-id");
        job.setOptions(options);
        return job;
    }

    private static void assertCut(Throwable e) {
        assertThat(e).isInstanceOfSatisfying(FeatureDisabledException.class,
                f -> assertThat(f.getFeature()).isEqualTo(HadoopOptions.FEATURE));
    }
}
