package graal.systems.iam.jdbc;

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
import graal.systems.core.Tenant;
import graal.systems.iam.IdentityProvider;
import graal.systems.iam.adapter.LocalIdentityProviderRepositoryAdapter;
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
import java.util.UUID;

import static com.ninja_squad.dbsetup.Operations.deleteAllFrom;
import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("jdbc-iam-test")
@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = RepositoryTestConfiguration.class)
public class R2DbcLocalIdentityProviderRepositoryAdapterImplIntegrationTests {

    private static DbSetupTracker TRACKER = new DbSetupTracker();

    @Autowired
    private Destination destination;

    @Autowired
    private LocalIdentityProviderRepositoryAdapter localIdentityProviderRepositoryAdapter;

    @BeforeEach
    public void init() {
        TRACKER.launchIfNecessary(new DbSetup(this.destination, CompositeOperation.sequenceOf(deleteAllFrom("s_iam.identity_provider"))));
    }

    @Test
    public void findIdentityById() {

        // Given
        Tenant tenant = getTenant();
        IdentityProvider identityProvider = this.localIdentityProviderRepositoryAdapter.createIdentityProvider(tenant, getIdentityProvider()).block();

        // When
        IdentityProvider result = this.localIdentityProviderRepositoryAdapter.findIdentityProviderById(tenant, identityProvider.getId()).block();

        // Then
        assertThat(result).isEqualTo(identityProvider);
    }

    @Test
    public void deleteIdentityByIdentity() {

        // Given
        Tenant tenant = getTenant();
        IdentityProvider identityProvider = this.localIdentityProviderRepositoryAdapter.createIdentityProvider(tenant, getIdentityProvider()).block();

        // When
        this.localIdentityProviderRepositoryAdapter.deleteIdentityProviderById(tenant, identityProvider.getId()).block();
        IdentityProvider result = this.localIdentityProviderRepositoryAdapter.findIdentityProviderById(tenant, identityProvider.getId()).block();

        // Then
        assertThat(result).isNull();
    }

    private IdentityProvider getIdentityProvider() {
        IdentityProvider identity = new IdentityProvider();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        identity.setId(UUID.randomUUID().toString());
        identity.setCreated(now);
        identity.setUpdated(now);
        identity.setId("Test");
        identity.setTenantId("platform-demo-azure");
        identity.setType("internal");
        identity.setName("First");
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        identity.setMetadata(metadata);
        return identity;
    }

    private Tenant getTenant() {
        Tenant tenant = new Tenant();
        tenant.setId("platform-demo-azure");
        return tenant;
    }
}
