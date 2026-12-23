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
import graal.systems.system.Project;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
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

import static com.ninja_squad.dbsetup.Operations.deleteAllFrom;
import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("jdbc-job-test")
@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = RepositoryTestConfiguration.class)
public class R2dbcWorkflowRepositoryAdapterImplIntegrationTests {

    private static DbSetupTracker TRACKER = new DbSetupTracker();

    @Autowired
    private Destination destination;

    @Autowired
    private WorkflowRepositoryAdapter workflowRepositoryAdapter;

    @BeforeEach
    public void init() {
        TRACKER.launchIfNecessary(new DbSetup(this.destination, CompositeOperation.sequenceOf(deleteAllFrom("s_system.workflow_run"), deleteAllFrom("s_system.workflow"))));
    }

    @Test
    public void findWorkflowById() {

        // Given
        Tenant tenant = getTenant();
        Workflow workflow = this.workflowRepositoryAdapter.createWorkflow(tenant, getProject(), getWorkflow()).block();

        // When
        Workflow result = this.workflowRepositoryAdapter.findWorkflowById(tenant, workflow.getId()).block();

        // Then
        assertThat(result).isEqualTo(workflow);
    }

    @Test
    public void findRunsByWorkflowId() {

        // Given
        Tenant tenant = getTenant();
        Workflow workflow = this.workflowRepositoryAdapter.createWorkflow(tenant, getProject(), getWorkflow()).block();
        WorkflowRun workflowRun = this.workflowRepositoryAdapter.createRunForWorkflow(tenant, workflow, getRun()).block();

        // When
        List<WorkflowRun> results = this.workflowRepositoryAdapter.findRunsByWorkflowId(tenant, workflow).collectList().block();

        // Then
        assertThat(results).hasSize(1).containsExactly(workflowRun);
    }

    @Test
    public void findRunByWorkflowIdAndRunId() {

        // Given
        Tenant tenant = getTenant();
        Workflow workflow = this.workflowRepositoryAdapter.createWorkflow(tenant, getProject(), getWorkflow()).block();
        WorkflowRun workflowRun = this.workflowRepositoryAdapter.createRunForWorkflow(tenant, workflow, getRun()).block();

        // When
        WorkflowRun result = this.workflowRepositoryAdapter.findRunByWorkflowIdAndRunId(tenant, workflow.getId(), workflowRun.getId()).block();

        // Then
        assertThat(result).isEqualTo(workflowRun);

    }

    @Test
    public void deleteWorkflowByWorkflow() {

        // Given
        Tenant tenant = getTenant();
        Workflow workflow = this.workflowRepositoryAdapter.createWorkflow(tenant, getProject(), getWorkflow()).block();

        // When
        this.workflowRepositoryAdapter.deleteWorkflow(tenant, workflow).block();
        Workflow result = this.workflowRepositoryAdapter.findWorkflowById(tenant, workflow.getId()).block();

        // Then
        assertThat(result).isNull();
    }

    @Test
    public void deleteRunForWorkflow() {

        // Given
        Tenant tenant = getTenant();
        Workflow workflow = this.workflowRepositoryAdapter.createWorkflow(tenant, getProject(), getWorkflow()).block();
        WorkflowRun workflowRun = this.workflowRepositoryAdapter.createRunForWorkflow(tenant, workflow, getRun()).block();

        // When
        this.workflowRepositoryAdapter.deleteRunForWorkflow(tenant, workflow, workflowRun).block();
        WorkflowRun result = this.workflowRepositoryAdapter.findRunByWorkflowIdAndRunId(tenant, workflow.getId(), workflowRun.getId()).block();

        // Then
        assertThat(result).isNull();
    }

    private WorkflowRun getRun() {
        WorkflowRun workflowRun = new WorkflowRun();
        // The domain sets the identifier (UUID) and the owner before the repository: we do the same.
        workflowRun.setId(java.util.UUID.randomUUID().toString());
        workflowRun.setOwner("owner-1");
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        workflowRun.setCreated(now);
        workflowRun.setUpdated(now);
        workflowRun.setInfrastructureId("infrastructure1");
        workflowRun.setName("Test");
        workflowRun.setStatus("unknown");
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        workflowRun.setMetadata(metadata);
        return workflowRun;
    }

    private Workflow getWorkflow() {
        Workflow workflow = new Workflow();
        // The domain sets the identifier (UUID) and the owner before the repository: we do the same.
        workflow.setId(java.util.UUID.randomUUID().toString());
        workflow.setOwner("owner-1");
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        workflow.setCreated(now);
        workflow.setUpdated(now);
        workflow.setProjectId("test-project_id");
        workflow.setIdentityId("identity-id1");
        workflow.setName("Test");
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        workflow.setMetadata(metadata);
        return workflow;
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
