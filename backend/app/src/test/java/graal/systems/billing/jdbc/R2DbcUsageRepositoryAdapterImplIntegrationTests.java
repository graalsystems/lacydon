package graal.systems.billing.jdbc;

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
import graal.systems.core.ProductType;
import graal.systems.core.Usage;
import graal.systems.billing.UsageForTypeAndReference;
import graal.systems.billing.adapter.UsageRepositoryAdapter;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.ninja_squad.dbsetup.Operations.deleteAllFrom;
import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("jdbc-billing-test")
@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = RepositoryTestConfiguration.class)
public class R2DbcUsageRepositoryAdapterImplIntegrationTests {

    private static DbSetupTracker TRACKER = new DbSetupTracker();

    @Autowired
    private Destination destination;

    @Autowired
    private UsageRepositoryAdapter localUsageRepositoryAdapter;

    @BeforeEach
    public void init() {
        TRACKER.launchIfNecessary(new DbSetup(this.destination, CompositeOperation.sequenceOf(deleteAllFrom("s_billing.usage"))));
    }

    @Test
    public void getUsageFor() {

        // Given
        Tenant tenant = getTenant();
        Instant now = Instant.now();

        Usage usage1 = new Usage();
        usage1.setCreated(now.minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS));
        usage1.setProductType(ProductType.INSTANCE);
        usage1.setProductReference("Standard_G0");
        usage1.setQuantity(100L);
        usage1.setId("Test1");
        usage1.setDimensions(Map.of("project_id", "project1", "job_id", "job1"));
        this.localUsageRepositoryAdapter.createUsage(tenant, usage1).block();

        Usage usage1b = new Usage();
        usage1b.setCreated(now.minus(1, ChronoUnit.DAYS).minus(1, ChronoUnit.MICROS).truncatedTo(ChronoUnit.MICROS));
        usage1b.setProductType(ProductType.INSTANCE);
        usage1b.setProductReference("Standard_G0");
        usage1b.setQuantity(150L);
        usage1b.setId("Test1b");
        usage1b.setDimensions(Map.of("project_id", "project1", "job_id", "job1"));
        this.localUsageRepositoryAdapter.createUsage(tenant, usage1b).block();

        Usage usage2 = new Usage();
        usage2.setCreated(now.minus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS));
        usage2.setProductType(ProductType.INSTANCE);
        usage2.setProductReference("Standard_G0");
        usage2.setQuantity(200L);
        usage2.setId("Test2");
        usage2.setDimensions(Map.of("project_id", "project1", "job_id", "job2"));
        this.localUsageRepositoryAdapter.createUsage(tenant, usage2).block();

        Usage usage2b = new Usage();
        usage2b.setCreated(now.minus(4, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS));
        usage2b.setProductType(ProductType.INSTANCE);
        usage2b.setProductReference("Standard_G1");
        usage2b.setQuantity(199L);
        usage2b.setId("Test2");
        usage2b.setDimensions(Map.of("project_id", "project1", "job_id", "job2"));
        this.localUsageRepositoryAdapter.createUsage(tenant, usage2b).block();

        Usage usage3 = new Usage();
        usage3.setCreated(now.minus(3, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS));
        usage3.setProductType(ProductType.INSTANCE);
        usage3.setProductReference("Standard_G0");
        usage3.setQuantity(300L);
        usage3.setId("Test3");
        usage3.setDimensions(Map.of("project_id", "project2", "job_id", "job3"));
        this.localUsageRepositoryAdapter.createUsage(tenant, usage3).block();

        // When
        List<UsageForTypeAndReference> result1 = this.localUsageRepositoryAdapter.getUsageFor(tenant, Map.of("project_id", "project1"), null, null).block();

        UsageForTypeAndReference expected1 = new UsageForTypeAndReference();
        expected1.setTotal(new BigDecimal(usage1.getQuantity() + usage1b.getQuantity() + usage2.getQuantity()));
        expected1.setUsage(Arrays.asList(new BigDecimal(usage2.getQuantity()), new BigDecimal(usage1.getQuantity() + usage1b.getQuantity())));
        expected1.setPeriod(Arrays.asList(now.minus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MINUTES), now.minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MINUTES)));
        expected1.setProductType(ProductType.INSTANCE);
        expected1.setProductReference("Standard_G0");

        UsageForTypeAndReference expected1b = new UsageForTypeAndReference();
        expected1b.setTotal(new BigDecimal(usage2b.getQuantity()));
        expected1b.setUsage(Arrays.asList(new BigDecimal(usage2b.getQuantity())));
        expected1b.setPeriod(Arrays.asList(now.minus(4, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MINUTES)));
        expected1b.setProductType(ProductType.INSTANCE);
        expected1b.setProductReference("Standard_G1");
        // The repository groups by product with no guaranteed order between products (the order is within each series).
        assertThat(result1).containsExactlyInAnyOrder(expected1b, expected1);

        // When
        List<UsageForTypeAndReference> result2 = this.localUsageRepositoryAdapter.getUsageFor(tenant, Map.of("project_id", "project1", "job_id", "job1"), null, null).block();

        UsageForTypeAndReference expected2 = new UsageForTypeAndReference();
        expected2.setTotal(new BigDecimal(usage1.getQuantity().doubleValue() + usage1b.getQuantity().doubleValue()));
        expected2.setUsage(Arrays.asList(new BigDecimal(usage1.getQuantity().doubleValue() + usage1b.getQuantity().doubleValue())));
        expected2.setPeriod(Arrays.asList(now.minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MINUTES)));
        expected2.setProductType(ProductType.INSTANCE);
        expected2.setProductReference("Standard_G0");
        assertThat(result2).containsExactly(expected2);

        // When
        List<UsageForTypeAndReference> result3 = this.localUsageRepositoryAdapter.getUsageFor(tenant, null, null, null).block();

        UsageForTypeAndReference expected3 = new UsageForTypeAndReference();
        expected3.setTotal(new BigDecimal(usage1.getQuantity().doubleValue() + usage1b.getQuantity().doubleValue() + usage2.getQuantity().doubleValue() + usage3.getQuantity().doubleValue()));
        expected3.setUsage(Arrays.asList(new BigDecimal(usage3.getQuantity().doubleValue()), new BigDecimal(usage2.getQuantity().doubleValue()), new BigDecimal(usage1.getQuantity().doubleValue() + usage1b.getQuantity().doubleValue())));
        expected3.setPeriod(Arrays.asList(now.minus(3, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MINUTES), now.minus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MINUTES), now.minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MINUTES)));
        expected3.setProductType(ProductType.INSTANCE);
        expected3.setProductReference("Standard_G0");

        UsageForTypeAndReference expected3b = new UsageForTypeAndReference();
        expected3b.setTotal(new BigDecimal(usage2b.getQuantity()));
        expected3b.setUsage(Arrays.asList(new BigDecimal(usage2b.getQuantity())));
        expected3b.setPeriod(Arrays.asList(now.minus(4, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MINUTES)));
        expected3b.setProductType(ProductType.INSTANCE);
        expected3b.setProductReference("Standard_G1");
        assertThat(result3).containsExactlyInAnyOrder(expected3b, expected3);
    }

    @Test
    public void findUsages() {

        // Given
        Tenant tenant = getTenant();
        Usage usage = this.localUsageRepositoryAdapter.createUsage(tenant, getUsage()).block();

        // When
        Instant from = Instant.now().minusSeconds(10);
        Instant to = Instant.now().plusSeconds(10);
        List<Usage> result = this.localUsageRepositoryAdapter.findUsages(tenant, from, to).collectList().block();

        // Then
        assertThat(result).isEqualTo(Arrays.asList(usage));
    }

    private Usage getUsage() {
        Usage usage = new Usage();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        usage.setCreated(now);
        usage.setProductType(ProductType.INSTANCE);
        usage.setProductReference("Standard_G0");
        usage.setQuantity(100L);
        usage.setCreated(now);
        usage.setId("Test");
        Map<String, String> dimensions = new HashMap<>();
        dimensions.put("test", "value");
        usage.setDimensions(dimensions);
        return usage;
    }

    private Tenant getTenant() {
        Tenant tenant = new Tenant();
        tenant.setId("platform-demo-azure");
        return tenant;
    }
}
