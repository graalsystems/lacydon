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
import graal.systems.system.Workspace;
import graal.systems.system.adapter.WorkspaceRepositoryAdapter;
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
import java.util.Collections;

import static com.ninja_squad.dbsetup.Operations.deleteAllFrom;
import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("jdbc-job-test")
@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = RepositoryTestConfiguration.class)
public class R2dbcWorkspaceRepositoryAdapterImplIntegrationTests {

    private static DbSetupTracker TRACKER = new DbSetupTracker();

    @Autowired
    private Destination destination;

    @Autowired
    private WorkspaceRepositoryAdapter workspaceRepositoryAdapter;

    @BeforeEach
    public void init() {
        TRACKER.launchIfNecessary(new DbSetup(this.destination, CompositeOperation.sequenceOf(deleteAllFrom("s_system.workspace"))));
    }

    @Test
    public void findWorkspaceById() {

        // Given
        Tenant tenant = getTenant();
        Workspace workspace = this.workspaceRepositoryAdapter.createWorkspace(tenant, getWorkspace()).block();

        // When
        Workspace result = this.workspaceRepositoryAdapter.findWorkspaceById(tenant, workspace.getId()).block();

        // Then
        assertThat(result).isEqualTo(workspace);
    }

    @Test
    public void findWorkspaces() {

        // Given
        Tenant tenant = getTenant();
        Workspace workspace1 = this.workspaceRepositoryAdapter.createWorkspace(tenant, getWorkspace()).block();
        Workspace workspace2 = this.workspaceRepositoryAdapter.createWorkspace(tenant, getWorkspace()).block();
        Workspace workspace3 = this.workspaceRepositoryAdapter.createWorkspace(tenant, getWorkspace()).block();

        // When
        Page<Workspace> result = this.workspaceRepositoryAdapter.findWorkspaces(tenant, PageRequest.of(0, 2), ReadableRows.ALL).block();

        // Then
        assertThat(result.getTotalElements()).isEqualTo(3);
        assertThat(result.getTotalPages()).isEqualTo(2);
        assertThat(result.getSize()).isEqualTo(2);
        assertThat(result.getContent()).containsExactly(workspace3, workspace2);
    }

    @Test
    public void deleteWorkspaceByWorkspace() {

        // Given
        Tenant tenant = getTenant();
        Workspace workspace = this.workspaceRepositoryAdapter.createWorkspace(tenant, getWorkspace()).block();

        // When
        this.workspaceRepositoryAdapter.deleteWorkspace(tenant, workspace).block();
        Workspace result = this.workspaceRepositoryAdapter.findWorkspaceById(tenant, workspace.getId()).block();

        // Then
        assertThat(result).isNull();
    }

    /** SEC-12: a stopped workspace leaves the resource sum, resumed it comes back; no other tenant. */
    @Test
    public void runningWorkspacesFollowTheStoppedFlag() {

        // Given
        Tenant tenant = getTenant();
        Workspace kept = this.workspaceRepositoryAdapter.createWorkspace(tenant, getWorkspace()).block();
        Workspace stopped = this.workspaceRepositoryAdapter.createWorkspace(tenant, getWorkspace()).block();
        Tenant other = new Tenant();
        other.setId("other-tenant");
        this.workspaceRepositoryAdapter.createWorkspace(other, getWorkspace()).block();

        // When
        this.workspaceRepositoryAdapter.markWorkspaceStopped(tenant, stopped.getId(), true).block();

        // Then
        assertThat(this.workspaceRepositoryAdapter.findRunningWorkspacesOnInfrastructures(tenant).collectList().block())
                .extracting(Workspace::getId).containsExactly(kept.getId());

        this.workspaceRepositoryAdapter.markWorkspaceStopped(tenant, stopped.getId(), false).block();
        assertThat(this.workspaceRepositoryAdapter.findRunningWorkspacesOnInfrastructures(tenant).collectList().block())
                .extracting(Workspace::getId).containsExactlyInAnyOrder(kept.getId(), stopped.getId());

        // Another tenant's workspace is not marked from this one: 404, nothing written.
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                this.workspaceRepositoryAdapter.markWorkspaceStopped(other, kept.getId(), true).block())
                .isInstanceOf(graal.systems.core.NothingWrittenException.class);
    }

    private Workspace getWorkspace() {
        Workspace workspace = new Workspace();
        // The domain sets the identifier (UUID) and the owner before the repository: we do the same.
        workspace.setId(java.util.UUID.randomUUID().toString());
        workspace.setOwner("owner-1");
        workspace.setType("jupyter");
        workspace.setVersion("1");
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        workspace.setCreated(now);
        workspace.setUpdated(now);
        workspace.setInstanceType("s_v1");
        workspace.setInfrastructureId("infra-id1");
        workspace.setName("Test");
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        workspace.setMetadata(metadata);
        return workspace;
    }

    private Tenant getTenant() {
        Tenant tenant = new Tenant();
        tenant.setId("platform-demo-azure");
        return tenant;
    }

}
