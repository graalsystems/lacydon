package graal.systems.tenant.jdbc;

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
import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.tenant.adapter.TenantRegistryAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collections;

import static com.ninja_squad.dbsetup.Operations.deleteAllFrom;
import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("jdbc-tenant-test")
@org.springframework.boot.test.context.SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = RepositoryTestConfiguration.class)
public class R2dbcTenantRegistryAdapterImplIntegrationTests {

    private static DbSetupTracker TRACKER = new DbSetupTracker();

    @Autowired
    private Destination destination;

    @Autowired
    private TenantRegistryAdapter tenantRegistryAdapter;

    @BeforeEach
    public void init() {
        TRACKER.launchIfNecessary(new DbSetup(this.destination, CompositeOperation.sequenceOf(deleteAllFrom("s_tenant.tenant"))));
    }

    @Test
    public void findTenantById() {

        // Given
        Tenant tenant = getTenant();
        tenant = this.tenantRegistryAdapter.createTenant(tenant).block();

        // When
        Tenant result = this.tenantRegistryAdapter.findTenantById(tenant.getId()).block();

        // Then
        assertThat(result).isEqualTo(tenant);
    }

    @Test
    public void deleteTenantByTenant() {

        // Given
        Tenant tenant = getTenant();
        tenant = this.tenantRegistryAdapter.createTenant(tenant).block();

        // When
        this.tenantRegistryAdapter.deleteTenantById(tenant.getId()).block();
        Mono<Tenant> result = this.tenantRegistryAdapter.findTenantById(tenant.getId());

        // Then
        // An absent tenant returns an EMPTY Mono: the manager decides (TenantManager,
        // switchIfEmpty); the repository's TENANT_NOT_FOUND error is removed on purpose.
        StepVerifier
                .create(result)
                .verifyComplete();
    }

    private Tenant getTenant() {
        Tenant tenant = new Tenant();
        tenant.setId("platform-demo-azure");
        tenant.setName("Default tenant (only for demo purpose)");
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        tenant.setCreated(now);
        tenant.setUpdated(now);
        tenant.setEmail("root@graal.systems");
        tenant.setRealm("idddppp");
        tenant.setSku("demo");
        tenant.setType("standard"); // NOT NULL in the database, set by the domain before the repository
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        tenant.setMetadata(metadata);
        return tenant;
    }

}
