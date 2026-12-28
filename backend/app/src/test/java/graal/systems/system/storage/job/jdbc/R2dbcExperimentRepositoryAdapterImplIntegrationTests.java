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

import graal.systems.security.rbac.ReadableRows;
import org.springframework.test.context.ActiveProfiles;
import com.ninja_squad.dbsetup.DbSetup;
import com.ninja_squad.dbsetup.DbSetupTracker;
import com.ninja_squad.dbsetup.destination.Destination;
import com.ninja_squad.dbsetup.operation.CompositeOperation;
import graal.systems.system.*;
import graal.systems.system.adapter.ExperimentRepositoryAdapter;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static com.ninja_squad.dbsetup.Operations.deleteAllFrom;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * INTEGRATION test: it runs Liquibase then purges {@code s_system.experiment_run} and
 * {@code s_system.experiment} on the database of {@code src/test/resources/application-jdbc-job-test.yml}
 * ({@code localhost:5432/master}). Named {@code *IntegrationTests}, it only runs under
 * failsafe ({@code -Dskip.integration.tests=false}) and never again in an ordinary {@code verify},
 * where it targeted whatever PostgreSQL was on :5432. Move to Testcontainers: C9.
 */
@ActiveProfiles("jdbc-job-test")
@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = RepositoryTestConfiguration.class)
public class R2dbcExperimentRepositoryAdapterImplIntegrationTests {

    private static DbSetupTracker TRACKER = new DbSetupTracker();

    @Autowired
    private Destination destination;

    @Autowired
    private ExperimentRepositoryAdapter experimentRepositoryAdapter;

    @BeforeEach
    public void init() {
        TRACKER.launchIfNecessary(new DbSetup(this.destination, CompositeOperation.sequenceOf(deleteAllFrom("s_system.experiment_run"), deleteAllFrom("s_system.experiment"))));
    }

    @Test
    public void findExperimentById() {

        // Given
        Tenant tenant = getTenant();
        Experiment experiment = this.experimentRepositoryAdapter.createExperiment(tenant, getProject(), getExperiment()).block();

        // When
        Experiment result = this.experimentRepositoryAdapter.findExperimentById(tenant, getProject(), experiment.getId()).block();

        // Then
        assertThat(result).isEqualTo(experiment);
    }

    @Test
    public void findExperimentsByName() {

        // Given
        Tenant tenant = getTenant();
        Experiment experiment = this.experimentRepositoryAdapter.createExperiment(tenant, getProject(), getExperiment()).block();
        Experiment newExperiment = this.experimentRepositoryAdapter.createExperiment(tenant, getProject(), getNewExperiment()).block();

        // When
        Page<Experiment> result = this.experimentRepositoryAdapter.findExperiments(tenant, getProject(), PageRequest.of(0, 1), Optional.of(experiment.getName()), ReadableRows.ALL).block();
        System.out.print(result.getContent());
        // Then
        assertThat(result.getContent().get(0)).isEqualTo(experiment);
    }

    @Test
    public void findExperiments() {

        // Given
        Tenant tenant = getTenant();
        Experiment experiment = this.experimentRepositoryAdapter.createExperiment(tenant, getProject(), getExperiment()).block();

        // When
        Page<Experiment> result = this.experimentRepositoryAdapter.findExperiments(tenant, getProject(), PageRequest.of(0, 1), Optional.empty(), ReadableRows.ALL).block();

        // Then
        assertThat(result.getContent().get(0)).isEqualTo(experiment);
    }

    @Test
    public void updateExperiment() {

        // Given
        Tenant tenant = getTenant();
        Experiment experiment = this.experimentRepositoryAdapter.createExperiment(tenant, getProject(), getExperiment()).block();
        Experiment newExperiement = this.experimentRepositoryAdapter.updateExperiment(tenant, getProject(), getUpdatedExperiment(experiment)).block();

        // When
        Experiment result = this.experimentRepositoryAdapter.findExperimentById(tenant, getProject(), experiment.getId()).block();

        // Then
        assertThat(result).isEqualTo(newExperiement);
    }

    @Test
    public void deleteExperiment() {

        // Given
        Tenant tenant = getTenant();
        Experiment experiment = this.experimentRepositoryAdapter.createExperiment(tenant, getProject(), getExperiment()).block();

        // When
        this.experimentRepositoryAdapter.deleteExperiment(tenant, getProject(), experiment).block();
        Experiment result = this.experimentRepositoryAdapter.findExperimentById(tenant, getProject(), experiment.getId()).block();

        // Then
        assertThat(result).isNull();
    }

    @Test
    public void findExperimentRunById() {

        // Given
        Tenant tenant = getTenant();
        Experiment experiment = this.experimentRepositoryAdapter.createExperiment(tenant, getProject(), getExperiment()).block();
        ExperimentRun experimentRun = this.experimentRepositoryAdapter.createRunForExperiment(tenant, getProject(), experiment, getExperimentRun(experiment)).block();

        // When
        ExperimentRun result = this.experimentRepositoryAdapter.findExperimentRunById(tenant, getProject(), experiment, experimentRun.getId()).block();

        // Then
        assertThat(result).isEqualTo(experimentRun);
    }

    @Test
    public void deleteExperimentRunById() {

        // Given
        Tenant tenant = getTenant();
        Experiment experiment = this.experimentRepositoryAdapter.createExperiment(tenant, getProject(), getExperiment()).block();
        ExperimentRun experimentRun = this.experimentRepositoryAdapter.createRunForExperiment(tenant, getProject(), experiment, getExperimentRun(experiment)).block();

        // When
        this.experimentRepositoryAdapter.deleteExperimentRunById(tenant, getProject(), experiment, experimentRun.getId()).block();
        ExperimentRun result = this.experimentRepositoryAdapter.findExperimentRunById(tenant, getProject(), experiment, experimentRun.getId()).block();

        // Then
        assertThat(result).isNull();
    }

    @Test
    public void updateExperimentRun() {

        // Given
        Tenant tenant = getTenant();
        Experiment experiment = this.experimentRepositoryAdapter.createExperiment(tenant, getProject(), getExperiment()).block();
        ExperimentRun experimentRun = this.experimentRepositoryAdapter.createRunForExperiment(tenant, getProject(), experiment, getExperimentRun(experiment)).block();
        ExperimentRun newExperimentRun = this.experimentRepositoryAdapter.updateExperimentRun(tenant, getProject(), getExperimentRunUpdated(experimentRun)).block();

        // When
        ExperimentRun result = this.experimentRepositoryAdapter.findExperimentRunById(tenant, getProject(), experiment, experimentRun.getId()).block();

        // Then
        assertThat(result).isEqualTo(newExperimentRun);
    }

    @Test
    public void findExperimentByRunId() {

        // Given
        Tenant tenant = getTenant();
        Project project = getProject();

        Experiment experiment = this.experimentRepositoryAdapter.createExperiment(tenant, project, getExperiment()).block();
        ExperimentRun experimentRun = this.experimentRepositoryAdapter.createRunForExperiment(tenant, project, experiment, getExperimentRun(experiment)).block();

        // When
        Experiment result = this.experimentRepositoryAdapter.findExperimentByRunId(tenant, project, experimentRun.getId()).block();

        // Then
        assertThat(result).isEqualTo(experiment);

    }

    @Test
    public void getRunMetric() {

            // Given
            Tenant tenant = getTenant();
            Project project = getProject();

            Experiment experiment = this.experimentRepositoryAdapter.createExperiment(tenant, project, getExperiment()).block();
            ExperimentRun experimentRun = this.experimentRepositoryAdapter.createRunForExperiment(tenant, project, experiment, getExperimentRun(experiment)).block();
            RunMetric runMetric = this.experimentRepositoryAdapter.logRunMetric(tenant, project, experiment, experimentRun, getRunMetric(experimentRun)).block();

            // When
            List<RunMetric> result = this.experimentRepositoryAdapter.getRunMetrics(tenant, project, experiment, experimentRun).collectList().block();

            // Then
            assertThat(result).isEqualTo(Arrays.asList(runMetric));

    }

    @Test
    public void getExperimentRunMetric() {

        // Given
        Tenant tenant = getTenant();
        Project project = getProject();

        Experiment experiment = this.experimentRepositoryAdapter.createExperiment(tenant, project, getExperiment()).block();
        ExperimentRun experimentRun = this.experimentRepositoryAdapter.createRunForExperiment(tenant, project, experiment, getExperimentRun(experiment)).block();
        RunMetric runMetric = this.experimentRepositoryAdapter.logRunMetric(tenant, project, experiment, experimentRun, getRunMetric(experimentRun)).block();
        RunMetric secondRunMetric = this.experimentRepositoryAdapter.logRunMetric(tenant, project, experiment, experimentRun, getRunSecondMetric(experimentRun)).block();

        // When
        List<RunMetric> result = this.experimentRepositoryAdapter.getExperimentMetrics(tenant, project, experiment).collectList().block();

        // Then
        assertThat(result).contains(runMetric);
        assertThat(result).contains(secondRunMetric);

    }


    private Tenant getTenant() {
        Tenant tenant = new Tenant();
        tenant.setId("platform-demo-azure");
        return tenant;
    }

    private Project getProject() {
        Project project = new Project();
        project.setId("test-project_id");
        return project;
    }

    private Experiment getExperiment() {
        Experiment experiment = new Experiment();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        experiment.setId(UUID.randomUUID().toString());
        experiment.setCreated(now);
        experiment.setUpdated(now);
        experiment.setProjectId("test-project_id");
        experiment.setName("Test");
        experiment.setOwner("ExperimentOwner");
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        experiment.setMetadata(metadata);
        return experiment;
    }

    private Experiment getNewExperiment() {
        Experiment experiment = new Experiment();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        experiment.setId(UUID.randomUUID().toString());
        experiment.setCreated(now);
        experiment.setUpdated(now);
        experiment.setProjectId("test-project_id");
        experiment.setName("Test_2");
        experiment.setOwner("ExperimentOwner");
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        experiment.setMetadata(metadata);
        return experiment;
    }

    private Experiment getUpdatedExperiment(Experiment oldExperiment) {
        Experiment newExperiment = new Experiment();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        newExperiment.setId(oldExperiment.getId());
        newExperiment.setCreated(oldExperiment.getCreated());
        newExperiment.setUpdated(now);
        newExperiment.setProjectId("test-project_id");
        newExperiment.setName("Test2");
        newExperiment.setOwner("ExperimentOwner");
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        newExperiment.setMetadata(metadata);
        return newExperiment;
    }

    private ExperimentRun getExperimentRun(Experiment experiment) {
        ExperimentRun run = new ExperimentRun();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        run.setId(UUID.randomUUID().toString());
        run.setStart(now);
        run.setUpdate(now);
        run.setEnd(now);
        run.setExperimentId(experiment.getId());
        run.setArtifactUri("artifact_uri");
        run.setStatus("RUNNING");
        run.setProjectId("test-project_id");
        run.setName("RunTest");
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        run.setMetadata(metadata);
        return run;
    }

    private ExperimentRun getExperimentRunUpdated(ExperimentRun run) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        run.setUpdate(now);
        run.setStatus("KILLED");
        return run;
    }

    private RunMetric getRunMetric(ExperimentRun run) {
        RunMetric runMetric = new RunMetric();
        runMetric.setRunId(run.getId());
        runMetric.setKey("key");
        runMetric.setValue(1.00);
        runMetric.setStep(0);
        runMetric.setTimestamp(1706173282490L);
        return runMetric;
    }

    private RunMetric getRunSecondMetric(ExperimentRun run) {
        RunMetric runMetric = new RunMetric();
        runMetric.setRunId(run.getId());
        runMetric.setKey("key");
        runMetric.setValue(0.90);
        runMetric.setStep(1);
        runMetric.setTimestamp(1706173282491L);
        return runMetric;
    }
}
