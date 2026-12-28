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
import graal.systems.system.Change;
import graal.systems.system.DataWarehouse;
import graal.systems.system.adapter.ChangeRepositoryAdapter;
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
import java.util.Arrays;
import java.util.List;

import static com.ninja_squad.dbsetup.Operations.deleteAllFrom;
import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("jdbc-job-test")
@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = RepositoryTestConfiguration.class)
public class R2dbcChangeRepositoryAdapterImplIntegrationTests {

    private static DbSetupTracker TRACKER = new DbSetupTracker();

    @Autowired
    private Destination destination;

    @Autowired
    private ChangeRepositoryAdapter changeRepositoryAdapter;

    @BeforeEach
    public void init() {
        TRACKER.launchIfNecessary(new DbSetup(this.destination, CompositeOperation.sequenceOf(deleteAllFrom("s_system.change"))));
    }

    @Test
    public void findChanges() {

        // Given
        Tenant tenant = getTenant();
        DataWarehouse dataWarehouse = getDataWarehouse();
        this.changeRepositoryAdapter.addChanges(tenant, dataWarehouse, getChanges()).block();

        // When
        Page<Change> result = this.changeRepositoryAdapter.findChanges(tenant, dataWarehouse, PageRequest.of(0, 2)).block();

        // Then
        Change change1 = getChange1();
        Change change2 = getChange2();

        assertThat(result.getTotalElements()).isEqualTo(3);
        assertThat(result.getTotalPages()).isEqualTo(2);
        assertThat(result.getSize()).isEqualTo(2);
        // `executed` is the write instant: the test setup recomputes it, we do not compare it.
        assertThat(result.getContent()).usingRecursiveFieldByFieldElementComparatorIgnoringFields("executed")
                .containsExactly(change1, change2);
    }

    @Test
    public void addChanges_duplicates() {

        // Given
        Tenant tenant = getTenant();
        DataWarehouse dataWarehouse = getDataWarehouse();
        this.changeRepositoryAdapter.addChanges(tenant, dataWarehouse, getChanges()).block();
        this.changeRepositoryAdapter.addChanges(tenant, dataWarehouse, getChanges()).block();

        // When
        Page<Change> result = this.changeRepositoryAdapter.findChanges(tenant, dataWarehouse, PageRequest.of(0, 2)).block();

        // Then
        Change change1 = getChange1();
        Change change2 = getChange2();

        assertThat(result.getTotalElements()).isEqualTo(3);
        assertThat(result.getTotalPages()).isEqualTo(2);
        assertThat(result.getSize()).isEqualTo(2);
        // `executed` is the write instant: the test setup recomputes it, we do not compare it.
        assertThat(result.getContent()).usingRecursiveFieldByFieldElementComparatorIgnoringFields("executed")
                .containsExactly(change1, change2);
    }

    @Test
    public void findChanges_inTheOrderTheyWereExecuted() {
        Change first = getChange1();
        Change second = getChange2();
        Change third = getChange3();
        second.setExecuted(first.getExecuted().plusSeconds(1));
        third.setExecuted(first.getExecuted().plusSeconds(2));
        this.changeRepositoryAdapter.addChanges(getTenant(), getDataWarehouse(), Arrays.asList(third, second, first)).block();

        assertThat(this.changeRepositoryAdapter.findChanges(getTenant(), getDataWarehouse(), PageRequest.of(0, 2)).block().getContent())
                .extracting(Change::getId).containsExactly("id1", "id2");
        assertThat(this.changeRepositoryAdapter.findChanges(getTenant(), getDataWarehouse(), PageRequest.of(1, 2)).block().getContent())
                .extracting(Change::getId).containsExactly("id3");
    }

    private List<Change> getChanges() {
        Change change1 = getChange1();
        Change change2 = getChange2();
        Change change3 = getChange3();
        return Arrays.asList(change1, change2, change3);
    }

    private static Change getChange1() {
        Change change1 = new Change();
        change1.setId("id1");
        change1.setHash("hash1");
        change1.setOrder(1);
        change1.setAuthor("author");
        change1.setExecuted(Instant.now().truncatedTo(ChronoUnit.MICROS));
        change1.setDescription("Test");
        change1.setFilename("file1");
        change1.setType("type1");
        return change1;
    }

    private static Change getChange2() {
        Change change2 = new Change();
        change2.setId("id2");
        change2.setHash("hash2");
        change2.setOrder(1);
        change2.setAuthor("author");
        change2.setExecuted(Instant.now().truncatedTo(ChronoUnit.MICROS));
        change2.setDescription("Test");
        change2.setFilename("file2");
        change2.setType("type2");
        return change2;
    }

    private static Change getChange3() {
        Change change3 = new Change();
        change3.setId("id3");
        change3.setHash("hash1");
        change3.setOrder(1);
        change3.setAuthor("author");
        change3.setExecuted(Instant.now().truncatedTo(ChronoUnit.MICROS));
        change3.setDescription("Test");
        change3.setFilename("file3");
        change3.setType("type3");
        return change3;
    }

    private DataWarehouse getDataWarehouse() {
        DataWarehouse dataWarehouse = new DataWarehouse();
        dataWarehouse.setId("platform-demo-azure");
        return dataWarehouse;
    }

    private Tenant getTenant() {
        Tenant tenant = new Tenant();
        tenant.setId("platform-demo-azure");
        return tenant;
    }

}
