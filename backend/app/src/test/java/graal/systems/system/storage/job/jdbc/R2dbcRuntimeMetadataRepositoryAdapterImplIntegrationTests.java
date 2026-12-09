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
import graal.systems.system.Runtime;
import graal.systems.core.Tenant;
import graal.systems.system.adapter.RuntimeMetadataRepositoryAdapter;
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
public class R2dbcRuntimeMetadataRepositoryAdapterImplIntegrationTests {

    private static DbSetupTracker TRACKER = new DbSetupTracker();

    @Autowired
    private Destination destination;

    @Autowired
    private RuntimeMetadataRepositoryAdapter runtimeMetadataRepositoryAdapter;

    @BeforeEach
    public void init() {
        TRACKER.launchIfNecessary(new DbSetup(this.destination, CompositeOperation.sequenceOf(deleteAllFrom("s_system.runtime"))));
    }

    @Test
    public void findRuntimeById() {

        // Given
        Tenant tenant = getTenant();
        Runtime runtime = this.runtimeMetadataRepositoryAdapter.createRuntime(tenant, getRuntime()).block();

        // When
        Runtime result = this.runtimeMetadataRepositoryAdapter.findRuntimeById(tenant, runtime.getId()).block();

        // Then
        assertThat(result).isEqualTo(runtime);
    }

    @Test
    public void deleteRuntimeByRuntime() {

        // Given
        Tenant tenant = getTenant();
        Runtime runtime = this.runtimeMetadataRepositoryAdapter.createRuntime(tenant, getRuntime()).block();

        // When
        this.runtimeMetadataRepositoryAdapter.deleteRuntimeById(tenant, runtime.getId()).block();
        Runtime result = this.runtimeMetadataRepositoryAdapter.findRuntimeById(tenant, runtime.getId()).block();

        // Then
        assertThat(result).isNull();
    }

    private Runtime getRuntime() {
        Runtime runtime = new Runtime();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        runtime.setCreated(now);
        runtime.setUpdated(now);
        runtime.setId("Test");
        runtime.setName("Test");
        runtime.setJobId("Test");
        runtime.setTechnicalName("test:latest");
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        runtime.setMetadata(metadata);
        runtime.setScript("echo");
        return runtime;
    }

    private Tenant getTenant() {
        Tenant tenant = new Tenant();
        tenant.setId("platform-demo-azure");
        return tenant;
    }
}
