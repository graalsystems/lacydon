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
import graal.systems.system.InfrastructureTenantConfiguration;
import graal.systems.system.adapter.InfrastructureTenantConfigurationRepositoryAdapter;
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

import static com.ninja_squad.dbsetup.Operations.deleteAllFrom;
import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("jdbc-job-test")
@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = RepositoryTestConfiguration.class)
public class R2dbcInfrastructureTenantConfigurationRepositoryAdapterImplIntegrationTests {

    private static DbSetupTracker TRACKER = new DbSetupTracker();

    @Autowired
    private Destination destination;

    @Autowired
    private InfrastructureTenantConfigurationRepositoryAdapter configurationRepositoryAdapter;

    @BeforeEach
    public void init() {
        TRACKER.launchIfNecessary(new DbSetup(this.destination, CompositeOperation.sequenceOf(deleteAllFrom("s_system.infrastructure_tenant_configuration"))));
    }

    @Test
    public void findInfrastructureTenantConfigurationById() {

        // Given
        Tenant tenant = getTenant();
        InfrastructureTenantConfiguration configuration = this.configurationRepositoryAdapter.createConfiguration(tenant, getInfrastructure(), getInfrastructureTenantConfiguration()).block();

        // When
        InfrastructureTenantConfiguration result = this.configurationRepositoryAdapter.findConfigurationById(tenant, configuration.getId()).block();

        // Then
        assertThat(result).isEqualTo(configuration);
    }

    @Test
    public void findInfrastructureTenantConfigurationByInfrastructure() {

        // Given
        Tenant tenant = getTenant();
        InfrastructureTenantConfiguration configuration = this.configurationRepositoryAdapter.createConfiguration(tenant, getInfrastructure(), getInfrastructureTenantConfiguration()).block();

        // When
        InfrastructureTenantConfiguration result = this.configurationRepositoryAdapter.findConfigurationByInfrastructure(tenant, getInfrastructure()).block();

        // Then
        assertThat(result).isEqualTo(configuration);
    }

    @Test
    public void deleteInfrastructureTenantConfigurationByInfrastructureTenantConfiguration() {

        // Given
        Tenant tenant = getTenant();
        InfrastructureTenantConfiguration configuration = this.configurationRepositoryAdapter.createConfiguration(tenant, getInfrastructure(), getInfrastructureTenantConfiguration()).block();

        // When
        this.configurationRepositoryAdapter.deleteConfigurationById(tenant, configuration.getId()).block();
        InfrastructureTenantConfiguration result = this.configurationRepositoryAdapter.findConfigurationById(tenant, configuration.getId()).block();

        // Then
        assertThat(result).isNull();
    }

    private Infrastructure getInfrastructure() {
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId("infra");
        return infrastructure;
    }

    private InfrastructureTenantConfiguration getInfrastructureTenantConfiguration() {
        InfrastructureTenantConfiguration configuration = new InfrastructureTenantConfiguration();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        configuration.setCreated(now);
        configuration.setUpdated(now);
        configuration.setId("Test");
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        configuration.setMetadata(metadata);
        return configuration;
    }

    private Tenant getTenant() {
        Tenant tenant = new Tenant();
        tenant.setId("platform-demo-azure");
        return tenant;
    }
}
