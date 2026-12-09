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
import graal.systems.core.Metadata;
import graal.systems.system.Project;
import graal.systems.core.Tenant;
import graal.systems.system.adapter.ProjectRepositoryAdapter;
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

import static com.ninja_squad.dbsetup.Operations.deleteAllFrom;
import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("jdbc-job-test")
@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = RepositoryTestConfiguration.class)
public class R2dbcProjectRepositoryAdapterImplIntegrationTests {

    private static DbSetupTracker TRACKER = new DbSetupTracker();

    @Autowired
    private Destination destination;

    @Autowired
    private ProjectRepositoryAdapter projectRepositoryAdapter;

    @BeforeEach
    public void init() {
        TRACKER.launchIfNecessary(new DbSetup(this.destination, CompositeOperation.sequenceOf(deleteAllFrom("s_system.project"))));
    }

    @Test
    public void findProjectById() {

        // Given
        Tenant tenant = getTenant();
        Project project = this.projectRepositoryAdapter.createProject(tenant, getProject()).block();

        // When
        Project result = this.projectRepositoryAdapter.findProjectById(tenant, project.getId()).block();

        // Then
        assertThat(result).isEqualTo(project);
    }

    @Test
    public void deleteProjectByProject() {

        // Given
        Tenant tenant = getTenant();
        Project project = this.projectRepositoryAdapter.createProject(tenant, getProject()).block();

        // When
        this.projectRepositoryAdapter.deleteProject(tenant, project).block();
        Project result = this.projectRepositoryAdapter.findProjectById(tenant, project.getId()).block();

        // Then
        assertThat(result).isNull();
    }

    private Project getProject() {
        Project project = new Project();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        project.setCreated(now);
        project.setBadge("sqdqsd");
        project.setUpdated(now);
        project.setId("Test");
        project.setName("Test");
        project.setScope("user");
        project.setDescription("Test");
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        project.setMetadata(metadata);
        return project;
    }

    private Tenant getTenant() {
        Tenant tenant = new Tenant();
        tenant.setId("platform-demo-azure");
        return tenant;
    }
}
