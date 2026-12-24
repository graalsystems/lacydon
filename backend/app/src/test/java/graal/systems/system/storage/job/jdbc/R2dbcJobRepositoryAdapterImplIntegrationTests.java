package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */


import org.springframework.test.context.ActiveProfiles;
import com.ninja_squad.dbsetup.DbSetup;
import com.ninja_squad.dbsetup.DbSetupTracker;
import com.ninja_squad.dbsetup.destination.Destination;
import com.ninja_squad.dbsetup.operation.CompositeOperation;
import graal.systems.system.*;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static com.ninja_squad.dbsetup.Operations.deleteAllFrom;
import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("jdbc-job-test")
@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = RepositoryTestConfiguration.class)
public class R2dbcJobRepositoryAdapterImplIntegrationTests {

    private static DbSetupTracker TRACKER = new DbSetupTracker();

    @Autowired
    private Destination destination;

    @Autowired
    private JobRepositoryAdapter jobRepositoryAdapter;

    @BeforeEach
    public void init() {
        TRACKER.launchIfNecessary(new DbSetup(this.destination, CompositeOperation.sequenceOf(deleteAllFrom("s_system.run"), deleteAllFrom("s_system.job"))));
    }

    @Test
    public void findJobs() {

        // Given
        Tenant tenant = getTenant();
        Job job = this.jobRepositoryAdapter.createJob(tenant, getProject(), getJob()).block();

        // When
        List<Job> result = this.jobRepositoryAdapter.findJobsWithUserScope(tenant, Optional.empty()).collectList().block();

        // Then
        assertThat(result).hasSize(1);
        assertThat(result.get(0)).isEqualToIgnoringGivenFields(job, "options");
        assertThat(result.get(0).getOptions()).isEqualToIgnoringGivenFields(job.getOptions(), "definition");
    }

    @Test
    public void findJobsOfTypeLowcode() {

        // Given
        Tenant tenant = getTenant();
        Job job = this.jobRepositoryAdapter.createJob(tenant, getProject(), getJob()).block();

        // When
        List<Job> result = this.jobRepositoryAdapter.findJobsWithUserScope(tenant, Optional.of("spark")).collectList().block();

        // Then
        assertThat(result).isEmpty();

        // When
        result = this.jobRepositoryAdapter.findJobsWithUserScope(tenant, Optional.of("lowcode")).collectList().block();

        // Then
        assertThat(result).hasSize(1);
        assertThat(result.get(0)).isEqualToIgnoringGivenFields(job, "options");
        assertThat(result.get(0).getOptions()).isEqualToIgnoringGivenFields(job.getOptions(), "definition");
    }

    /**
     * Lot L05 (2026-10-11): a job whose options can no longer be read back (type from another version)
     * does not fail the list of active runs — it feeds the quota of every launch of the
     * tenant. It comes back without options, the run stays counted.
     */
    @Test
    public void anUnreadableJobDoesNotBreakTheActiveRuns() {
        Tenant tenant = getTenant();
        Job job = this.jobRepositoryAdapter.createJob(tenant, getProject(), getJob()).block();
        JobRun jobRun = this.jobRepositoryAdapter.createRunForJob(tenant, job, getRun(job)).block();
        new DbSetup(this.destination, com.ninja_squad.dbsetup.Operations.sql(
                "update s_system.job set options = '{\"type\":\"type-of-another-version\"}' where id = '" + job.getId() + "'")).launch();

        List<graal.systems.system.RunWithJob> result = this.jobRepositoryAdapter
                .findRunsOnInfrastructuresByStatuses(tenant, List.of("unknown")).collectList().block();

        assertThat(result).hasSize(1);
        assertThat(result.get(0).getRun().getId()).isEqualTo(jobRun.getId());
        assertThat(result.get(0).getJob().getId()).isEqualTo(job.getId());
        assertThat(result.get(0).getJob().getOptions()).isNull();
    }

    @Test
    public void findJobById() {

        // Given
        Tenant tenant = getTenant();
        Job job = this.jobRepositoryAdapter.createJob(tenant, getProject(), getJob()).block();

        // When
        Job result = this.jobRepositoryAdapter.findJobByJobId(tenant, job.getId()).block();

        // Then
        assertThat(result).isEqualToIgnoringGivenFields(job, "options");
        assertThat(result.getOptions()).isEqualToIgnoringGivenFields(job.getOptions(), "definition");
    }

    @Test
    public void findLatestRuns() {

        // Given
        Tenant tenant = getTenant();
        Job job = this.jobRepositoryAdapter.createJob(tenant, getProject(), getJob()).block();
        JobRun jobRun = this.jobRepositoryAdapter.createRunForJob(tenant, job, getRun(job)).block();

        // When
        List<RunWithJob> results = this.jobRepositoryAdapter.findLatestRunsWithUserScope(tenant, 5, Optional.empty()).collectList().block();

        // Then
        RunWithJob runWithJob = new RunWithJob();
        runWithJob.setRun(jobRun);
        runWithJob.setJob(job);
        assertThat(results).hasSize(1);
        assertThat(results.get(0).getJob()).isEqualToIgnoringGivenFields(runWithJob.getJob(),"options");
        assertThat(results.get(0).getRun()).isEqualToIgnoringGivenFields(runWithJob.getRun(),"options");
        assertThat(results.get(0).getJob().getOptions()).isEqualToIgnoringGivenFields(job.getOptions(), "definition");
    }

    @Test
    public void getStatsByJobId() {

        // Given
        Tenant tenant = getTenant();
        Job job1 = this.jobRepositoryAdapter.createJob(tenant, getProject(), getJob()).block();
        JobRun jobRun1 = this.jobRepositoryAdapter.createRunForJob(tenant, job1, getRun(job1)).block();
        jobRun1.setStatus("failed");
        this.jobRepositoryAdapter.updateRun(tenant, job1, jobRun1).block();
        JobRun jobRun2 = this.jobRepositoryAdapter.createRunForJob(tenant, job1, getRun(job1)).block();
        jobRun2.setStatus("complete");
        this.jobRepositoryAdapter.updateRun(tenant, job1, jobRun2).block();
        JobRun jobRun3 = this.jobRepositoryAdapter.createRunForJob(tenant, job1, getRun(job1)).block();
        jobRun3.setStatus("unknown");
        this.jobRepositoryAdapter.updateRun(tenant, job1, jobRun3).block();

        Job job2 = this.jobRepositoryAdapter.createJob(tenant, getProject(), getJob()).block();
        JobRun jobRun = this.jobRepositoryAdapter.createRunForJob(tenant, job2, getRun(job2)).block();
        jobRun.setStatus("failed");
        this.jobRepositoryAdapter.updateRun(tenant, job1, jobRun).block();

        // When
        RunStats results = this.jobRepositoryAdapter.getStatsByJobId(tenant, job1.getId()).block();

        // Then
        assertThat(results).isEqualTo(new RunStats(3, 1, 1, 1, 0));
    }

    @Test
    public void findRunsByJobId() {

        // Given
        Tenant tenant = getTenant();
        Job job = this.jobRepositoryAdapter.createJob(tenant, getProject(), getJob()).block();
        JobRun jobRun = this.jobRepositoryAdapter.createRunForJob(tenant, job, getRun(job)).block();

        // When
        List<JobRun> results = this.jobRepositoryAdapter.findRunsByJobId(tenant, job).collectList().block();

        // Then
        assertThat(results).hasSize(1).containsExactly(jobRun);
    }

    @Test
    public void findRunByJobIdAndRunId() {

        // Given
        Tenant tenant = getTenant();
        Job job = this.jobRepositoryAdapter.createJob(tenant, getProject(), getJob()).block();
        JobRun jobRun = this.jobRepositoryAdapter.createRunForJob(tenant, job, getRun(job)).block();

        // When
        JobRun result = this.jobRepositoryAdapter.findRunByJobIdAndRunId(tenant, job.getId(), jobRun.getId()).block();

        // Then
        assertThat(result).isEqualTo(jobRun);

    }

    @Test
    public void deleteJobByJob() {

        // Given
        Tenant tenant = getTenant();
        Job job = this.jobRepositoryAdapter.createJob(tenant, getProject(), getJob()).block();

        // When
        this.jobRepositoryAdapter.deleteJob(tenant, job).block();
        Job result = this.jobRepositoryAdapter.findJobByJobId(tenant, job.getId()).block();

        // Then
        assertThat(result).isNull();
    }

    @Test
    public void deleteRunForJob() {

        // Given
        Tenant tenant = getTenant();
        Job job = this.jobRepositoryAdapter.createJob(tenant, getProject(), getJob()).block();
        JobRun jobRun = this.jobRepositoryAdapter.createRunForJob(tenant, job, getRun(job)).block();

        // When
        this.jobRepositoryAdapter.deleteRunForJob(tenant, job, jobRun).block();
        JobRun result = this.jobRepositoryAdapter.findRunByJobIdAndRunId(tenant, job.getId(), jobRun.getId()).block();

        // Then
        assertThat(result).isNull();
    }

    private JobRun getRun(Job job) {
        JobRun jobRun = new JobRun();
        jobRun.setJobId(job.getId());
        // The domain sets the identifier (UUID) and the owner before the repository: we do the same.
        jobRun.setId(java.util.UUID.randomUUID().toString());
        jobRun.setOwner("owner-1");
        jobRun.setProjectId(job.getProjectId());
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        jobRun.setCreated(now);
        jobRun.setUpdated(now);
        jobRun.setName("Test");
        jobRun.setInfrastructureId("infra-id");
        jobRun.setStatus("unknown");
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        jobRun.setMetadata(metadata);
        jobRun.setContinuous(false);
        return jobRun;
    }

    private Job getJob() {
        Job job = new Job();
        // The domain sets the identifier (UUID) and the owner before the repository: we do the same.
        job.setId(java.util.UUID.randomUUID().toString());
        job.setOwner("owner-1");
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        job.setCreated(now);
        job.setUpdated(now);
        job.setIdentityId("test-identity");
        job.setProjectId("test-project_id");
        job.setName("Test");
        job.setScope("user");
        job.setTimeoutSeconds(600L);
        job.setMaxRetries(1);
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        job.setMetadata(metadata);
        job.setOptions(new LowCodeOptions());
        job.setContinuous(false);
        return job;
    }

    private Tenant getTenant() {
        Tenant tenant = new Tenant();
        tenant.setId("platform-demo-azure");
        return tenant;
    }

    private Project getProject() {
        Project project = new Project();
        project.setId("default");
        return project;
    }
}
