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
import graal.systems.core.Application;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.iam.adapter.LocalApplicationRepositoryAdapter;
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

@ActiveProfiles("jdbc-iam-test")
@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = RepositoryTestConfiguration.class)
public class R2DbcLocalApplicationRepositoryAdapterImplIntegrationTests {

    private static DbSetupTracker TRACKER = new DbSetupTracker();

    @Autowired
    private Destination destination;

    @Autowired
    private LocalApplicationRepositoryAdapter localApplicationRepositoryAdapter;

    @BeforeEach
    public void init() {
        TRACKER.launchIfNecessary(new DbSetup(this.destination, CompositeOperation.sequenceOf(deleteAllFrom("s_iam.application"))));
    }

    @Test
    public void findApplicationById() {

        // Given
        Tenant tenant = getTenant();
        Application application = this.localApplicationRepositoryAdapter.createApplication(tenant, getApplication()).block();

        // When
        Application result = this.localApplicationRepositoryAdapter.findApplicationById(tenant, application.getId()).block();

        // Then
        assertThat(result).isEqualTo(application);
    }

    @Test
    public void deleteApplicationByApplication() {

        // Given
        Tenant tenant = getTenant();
        Application application = this.localApplicationRepositoryAdapter.createApplication(tenant, getApplication()).block();

        // When
        this.localApplicationRepositoryAdapter.deleteApplicationById(tenant, application.getId()).block();
        Application result = this.localApplicationRepositoryAdapter.findApplicationById(tenant, application.getId()).block();

        // Then
        assertThat(result).isNull();
    }

    private Application getApplication() {
        Application application = new Application();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        application.setCreated(now);
        application.setUserId("user-id");
        application.setTenantId("platform-demo-azure");
        application.setRemoteApplicationId("remote-app-id");
        application.setUpdated(now);
        application.setId("Test");
        application.setName("First");
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        application.setMetadata(metadata);
        return application;
    }

    private Tenant getTenant() {
        Tenant tenant = new Tenant();
        tenant.setId("platform-demo-azure");
        return tenant;
    }
}
