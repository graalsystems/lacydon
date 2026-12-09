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
import graal.systems.system.Quota;
import graal.systems.system.adapter.QuotaCurrentValueRepositoryAdapter;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;

import java.util.List;

import static com.ninja_squad.dbsetup.Operations.deleteAllFrom;
import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("jdbc-job-test")
@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = RepositoryTestConfiguration.class)
public class R2dbcQuotaCurrentValueRepositoryAdapterImplIntegrationTests {

    private static DbSetupTracker TRACKER = new DbSetupTracker();

    @Autowired
    private Destination destination;

    @Autowired
    private QuotaCurrentValueRepositoryAdapter quotaCurrentValueRepositoryAdapter;

    @BeforeEach
    public void init() {
        TRACKER.launchIfNecessary(new DbSetup(this.destination, CompositeOperation.sequenceOf(deleteAllFrom("s_system.quota_current"))));
    }

    @Test
    public void findCurrentValueForQuota_noValue() {

        // Given
        Tenant tenant = getTenant();

        // When
        Tuple2<String, Integer> result = this.quotaCurrentValueRepositoryAdapter.findCurrentValueForQuota(tenant, getQuota()).block();

        // Then
        assertThat(result).isNull();
    }

    @Test
    public void findCurrentValueForQuota_withValue() {

        // Given
        Tenant tenant = getTenant();
        this.quotaCurrentValueRepositoryAdapter.incrementOrDecrementValueForQuota(tenant, getQuota(), 2).block();

        // When
        Integer result = this.quotaCurrentValueRepositoryAdapter.findCurrentValueForQuota(tenant, getQuota()).block().getT2();

        // Then
        assertThat(result).isEqualTo(2);
    }

    @Test
    public void findCurrentValueForQuota_withNewValue() {

        // Given
        Tenant tenant = getTenant();
        Integer current = this.quotaCurrentValueRepositoryAdapter.incrementOrDecrementValueForQuota(tenant, getQuota(), 2).block().getT2();
        assertThat(current).isEqualTo(2);
        current = this.quotaCurrentValueRepositoryAdapter.incrementOrDecrementValueForQuota(tenant, getQuota(), 2).block().getT2();
        assertThat(current).isEqualTo(4);
        current = this.quotaCurrentValueRepositoryAdapter.incrementOrDecrementValueForQuota(tenant, getQuota(), -1).block().getT2();
        assertThat(current).isEqualTo(3);

        // When
        Integer result = this.quotaCurrentValueRepositoryAdapter.findCurrentValueForQuota(tenant, getQuota()).block().getT2();

        // Then
        assertThat(result).isEqualTo(3);
    }

    @Test
    public void findCurrentValueForQuotas() {

        // Given
        Tenant tenant = getTenant();
        Integer current = this.quotaCurrentValueRepositoryAdapter.incrementOrDecrementValueForQuota(tenant, getQuota(), 2).block().getT2();
        assertThat(current).isEqualTo(2);
        current = this.quotaCurrentValueRepositoryAdapter.incrementOrDecrementValueForQuota(tenant, getQuota(), 2).block().getT2();
        assertThat(current).isEqualTo(4);
        current = this.quotaCurrentValueRepositoryAdapter.incrementOrDecrementValueForQuota(tenant, getQuota(), -1).block().getT2();
        assertThat(current).isEqualTo(3);
        current = this.quotaCurrentValueRepositoryAdapter.incrementOrDecrementValueForQuota(tenant, getQuota1(), 1).block().getT2();
        assertThat(current).isEqualTo(1);

        // When
        List<Tuple2<String, Integer>> result = this.quotaCurrentValueRepositoryAdapter.findCurrentValueForQuotas(tenant, List.of(getQuota(), getQuota1())).collectList().block();

        // Then
        assertThat(result).isEqualTo(List.of(Tuples.of("key1", 3), Tuples.of("key2", 1)));
    }

    private Quota getQuota() {
        Quota quota = new Quota();
        quota.setKey("key1");
        return quota;
    }

    private Quota getQuota1() {
        Quota quota = new Quota();
        quota.setKey("key2");
        return quota;
    }

    private Tenant getTenant() {
        Tenant tenant = new Tenant();
        tenant.setId("platform-demo-azure");
        return tenant;
    }
}
