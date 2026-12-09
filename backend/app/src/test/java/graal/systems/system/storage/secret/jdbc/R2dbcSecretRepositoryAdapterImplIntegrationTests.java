package graal.systems.system.storage.secret.jdbc;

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
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.system.adapter.SecretRepositoryAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static com.ninja_squad.dbsetup.Operations.deleteAllFrom;
import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("jdbc-secret-test")
@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = RepositoryTestConfiguration.class)
public class R2dbcSecretRepositoryAdapterImplIntegrationTests {

    private static DbSetupTracker TRACKER = new DbSetupTracker();

    @Autowired
    private Destination destination;

    @Autowired
    private SecretRepositoryAdapter secretRepositoryAdapter;

    @BeforeEach
    public void init() {
        TRACKER.launchIfNecessary(new DbSetup(this.destination, CompositeOperation.sequenceOf(deleteAllFrom("s_system.secret"))));
    }

    @Test
    public void findSecretById() {

        // Given
        Tenant tenant = getTenant();
        Secret secret = this.secretRepositoryAdapter.createSecret(tenant, getSecret()).block();

        // When
        Secret result = this.secretRepositoryAdapter.findSecretById(tenant, secret.getId()).block();

        // Then
        assertThat(result).isEqualTo(secret);
    }

    @Test
    public void findSecretsByIds() {

        // Given
        Tenant tenant = getTenant();
        Secret secret = this.secretRepositoryAdapter.createSecret(tenant, getSecret()).block();
        Secret secret2 = this.secretRepositoryAdapter.createSecret(tenant, getSecret2()).block();

        // When
        List<Secret> result = this.secretRepositoryAdapter.findSecretsByIds(tenant, Arrays.asList(secret.getId(), secret2.getId())).collectList().block();

        // Then
        assertThat(result).containsExactly(secret, secret2);
    }

    @Test
    public void findSecretsByIds_noIds() {

        // Given
        Tenant tenant = getTenant();

        // When
        List<Secret> result = this.secretRepositoryAdapter.findSecretsByIds(tenant, Arrays.asList()).collectList().block();

        // Then
        assertThat(result).isEmpty();
    }

    @Test
    public void deleteSecretBySecret() {

        // Given
        Tenant tenant = getTenant();
        Secret secret = this.secretRepositoryAdapter.createSecret(tenant, getSecret()).block();

        // When
        this.secretRepositoryAdapter.deleteSecret(tenant, secret).block();
        Secret result = this.secretRepositoryAdapter.findSecretById(tenant, secret.getId()).block();

        // Then
        assertThat(result).isNull();
    }

    private Secret getSecret() {
        Secret secret = new Secret();
        secret.setId("Test");
        secret.setName("Test");
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        secret.setCreated(now);
        secret.setUpdated(now);
        secret.setData("Test");
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        secret.setMetadata(metadata);
        return secret;
    }

    private Secret getSecret2() {
        Secret secret = new Secret();
        secret.setId("Test2");
        secret.setName("Test2");
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        secret.setCreated(now);
        secret.setUpdated(now);
        secret.setData("Test2");
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        secret.setMetadata(metadata);
        return secret;
    }

    private Tenant getTenant() {
        Tenant tenant = new Tenant();
        tenant.setId("platform-demo-azure");
        return tenant;
    }
}
