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
import graal.systems.system.Infrastructure;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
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

import static com.ninja_squad.dbsetup.Operations.deleteAllFrom;
import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("jdbc-job-test")
@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = RepositoryTestConfiguration.class)
public class R2dbcInfrastructureRepositoryAdapterImplIntegrationTests {

    private static DbSetupTracker TRACKER = new DbSetupTracker();

    @Autowired
    private Destination destination;

    @Autowired
    private InfrastructureRepositoryAdapter infrastructureRepositoryAdapter;

    @BeforeEach
    public void init() {
        TRACKER.launchIfNecessary(new DbSetup(this.destination, CompositeOperation.sequenceOf(deleteAllFrom("s_system.infrastructure"))));
    }

    @Test
    public void findInfrastructureById_privateInfrastructure() {

        // Given
        Tenant tenant = getTenant();
        Infrastructure infrastructure = this.infrastructureRepositoryAdapter.createInfrastructure(tenant, getPrivateInfrastructure()).block();

        // When
        Infrastructure result = this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, infrastructure.getId()).block();

        // Then
        assertThat(result).isEqualTo(infrastructure);
    }

    @Test
    public void findInfrastructureById_privateInfrastructureNotFound() {

        // Given
        Tenant tenant = getTenant();
        Infrastructure infrastructure = this.infrastructureRepositoryAdapter.createInfrastructure(tenant, getPrivateInfrastructure()).block();

        // When
        Infrastructure result = this.infrastructureRepositoryAdapter.findInfrastructureById(getOtherTenant(), infrastructure.getId()).block();

        // Then
        assertThat(result).isNull();
    }

    @Test
    public void findInfrastructureById_publicInfrastructure() {

        // Given
        Tenant tenant = getTenant();
        Infrastructure infrastructure = this.infrastructureRepositoryAdapter.createInfrastructure(null, getPublicInfrastructure()).block();

        // When
        Infrastructure result = this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, infrastructure.getId()).block();

        // Then
        assertThat(result).isEqualTo(infrastructure);
    }

    @Test
    public void findInfrastructures() {

        // Given
        Tenant tenant = getTenant();
        Infrastructure infrastructure = this.infrastructureRepositoryAdapter.createInfrastructure(null, getPublicInfrastructure()).block();
        Infrastructure infrastructure2 = this.infrastructureRepositoryAdapter.createInfrastructure(tenant, getPrivateInfrastructure()).block();

        // When
        List<Infrastructure> results = this.infrastructureRepositoryAdapter.findInfrastructures(tenant).collectList().block();

        // Then
        assertThat(results).containsExactly(infrastructure, infrastructure2);
    }

    @Test
    public void findInfrastructures_onlyPublic() {

        // Given
        Tenant tenant = getTenant();
        Infrastructure infrastructure = this.infrastructureRepositoryAdapter.createInfrastructure(null, getPublicInfrastructure()).block();
        this.infrastructureRepositoryAdapter.createInfrastructure(tenant, getPrivateInfrastructure()).block();

        // When
        List<Infrastructure> results = this.infrastructureRepositoryAdapter.findInfrastructures(getOtherTenant()).collectList().block();

        // Then
        assertThat(results).containsExactly(infrastructure);
    }

    @Test
    public void deleteInfrastructureByInfrastructure() {

        // Given: a PRIVATE infrastructure of the tenant (before, this test created a "public" one with a
        // tenant, which reading never sees: it passed even if nothing was deleted)
        Tenant tenant = getTenant();
        Infrastructure infrastructure = this.infrastructureRepositoryAdapter.createInfrastructure(tenant, getPrivateInfrastructure()).block();
        assertThat(this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, infrastructure.getId()).block()).isNotNull();

        // When
        Boolean deleted = this.infrastructureRepositoryAdapter.deleteInfrastructure(tenant, infrastructure).block();
        Infrastructure result = this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, infrastructure.getId()).block();

        // Then
        assertThat(deleted).isTrue();
        assertThat(result).isNull();
    }

    @Test
    public void aTenantNeitherUpdatesNorDeletesAGlobalInfrastructure() {
        // 2026-10-03: a tenant's read sees the global ones, the write does not
        Tenant tenant = getTenant();
        Infrastructure global = this.infrastructureRepositoryAdapter.createInfrastructure(null, getPublicInfrastructure()).block();
        assertThat(this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, global.getId()).block()).isNotNull();

        global.setName("renamed by a tenant");
        assertThat(this.infrastructureRepositoryAdapter.updateInfrastructure(tenant, global).block()).as("update").isNull();
        assertThat(this.infrastructureRepositoryAdapter.deleteInfrastructure(tenant, global).block()).as("suppression").isFalse();
        assertThat(this.infrastructureRepositoryAdapter.findInfrastructureById(null, global.getId()).block().getName())
                .isNotEqualTo("renamed by a tenant");

        // the platform (without tenant) writes it
        assertThat(this.infrastructureRepositoryAdapter.deleteInfrastructure(null, global).block()).isTrue();
    }

    @Test
    public void updateInfrastructure_public() {

        // Given

        Infrastructure infrastructure = getPublicInfrastructure();
        infrastructure.getMetadata().any().put("logging-username", "value1");
        infrastructure = this.infrastructureRepositoryAdapter.createInfrastructure(null, infrastructure).block();

        // When
        infrastructure.setName("New name");
        infrastructure.getMetadata().any().put("logging-username", "new value2");
        infrastructure.getMetadata().any().put("logging-password", "new key");
        this.infrastructureRepositoryAdapter.updateInfrastructure(null, infrastructure).block();
        Infrastructure result = this.infrastructureRepositoryAdapter.findInfrastructureById(null, infrastructure.getId()).block();

        // Then
        assertThat(result).isNotNull();
        assertThat(result.getName()).isEqualTo("New name");
        assertThat(result.getMetadata().any().get("logging-username")).isEqualTo("new value2");
        assertThat(result.getMetadata().any().get("logging-password")).isEqualTo("new key");
    }

    @Test
    public void updateInfrastructure_private() {

        // Given
        Tenant tenant = getTenant();

        Infrastructure infrastructure = getPrivateInfrastructure();
        infrastructure.getMetadata().any().put("logging-username", "value1");
        infrastructure = this.infrastructureRepositoryAdapter.createInfrastructure(tenant, infrastructure).block();

        // When
        infrastructure.setName("New name");
        infrastructure.getMetadata().any().put("logging-username", "new value2");
        infrastructure.getMetadata().any().put("logging-password", "new key");
        this.infrastructureRepositoryAdapter.updateInfrastructure(tenant, infrastructure).block();
        Infrastructure result = this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, infrastructure.getId()).block();

        // Then
        assertThat(result).isNotNull();
        assertThat(result.getName()).isEqualTo("New name");
        assertThat(result.getMetadata().any().get("logging-username")).isEqualTo("new value2");
        assertThat(result.getMetadata().any().get("logging-password")).isEqualTo("new key");
    }

    private Infrastructure getPublicInfrastructure() {
        Infrastructure infrastructure = new Infrastructure();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        infrastructure.setCreated(now);
        infrastructure.setUpdated(now);
        infrastructure.setId("Test");
        infrastructure.setName("Test");
        infrastructure.setDescription("Test");
        infrastructure.setType("internal");
        infrastructure.setCountry("FR");
        infrastructure.setLocation("central");
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        infrastructure.setMetadata(metadata);
        return infrastructure;
    }

    private Infrastructure getPrivateInfrastructure() {
        Infrastructure infrastructure = new Infrastructure();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        infrastructure.setCreated(now);
        infrastructure.setUpdated(now);
        infrastructure.setId("Test2");
        infrastructure.setName("Test");
        infrastructure.setDescription("Test");
        infrastructure.setType("private");
        infrastructure.setCountry("FR");
        infrastructure.setLocation("custom");
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        infrastructure.setMetadata(metadata);
        return infrastructure;
    }

    private Tenant getTenant() {
        Tenant tenant = new Tenant();
        tenant.setId("platform-demo-azure");
        return tenant;
    }

    private Tenant getOtherTenant() {
        Tenant tenant = new Tenant();
        tenant.setId("other");
        return tenant;
    }
}
