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
import graal.systems.billing.adapter.LocalPaymentMethodRepositoryAdapter;
import graal.systems.core.PaymentMethod;
import graal.systems.core.Tenant;
import graal.systems.core.TrialDetails;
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
import java.util.List;
import java.util.Map;

import static com.ninja_squad.dbsetup.Operations.deleteAllFrom;
import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("jdbc-billing-test")
@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = RepositoryTestConfiguration.class)
public class R2DbcLocalPaymentMethodRepositoryAdapterImplIntegrationTests {

    private static DbSetupTracker TRACKER = new DbSetupTracker();

    @Autowired
    private Destination destination;

    @Autowired
    private LocalPaymentMethodRepositoryAdapter localPaymentMethodRepositoryAdapter;

    @BeforeEach
    public void init() {
        TRACKER.launchIfNecessary(new DbSetup(this.destination, CompositeOperation.sequenceOf(deleteAllFrom("s_billing.payment_method"))));
    }

    @Test
    public void findPaymentMethods() {

        // Given
        Tenant tenant = getTenant();
        PaymentMethod paymentMethod = this.localPaymentMethodRepositoryAdapter.createPaymentMethod(tenant, getPaymentMethod1()).block();

        // When
        List<PaymentMethod> result = this.localPaymentMethodRepositoryAdapter.findPaymentMethods(tenant).collectList().block();

        // Then
        assertThat(result).isEqualTo(Arrays.asList(paymentMethod));
    }

    @Test
    public void updateFavoritePaymentMethod() {

        // Given
        Tenant tenant = getTenant();
        PaymentMethod paymentMethod1 = this.localPaymentMethodRepositoryAdapter.createPaymentMethod(tenant, getPaymentMethod1()).block();
        PaymentMethod paymentMethod2 = this.localPaymentMethodRepositoryAdapter.createPaymentMethod(tenant, getPaymentMethod2()).block();

        // When
        this.localPaymentMethodRepositoryAdapter.updateFavoritePaymentMethod(tenant, paymentMethod1).block();

        // Then
        PaymentMethod result1 = this.localPaymentMethodRepositoryAdapter.findPaymentMethodById(tenant, paymentMethod1.getId()).block();
        assertThat(result1.getFavorite()).isEqualTo(Boolean.TRUE);

        PaymentMethod result2 = this.localPaymentMethodRepositoryAdapter.findPaymentMethodById(tenant, paymentMethod2.getId()).block();
        assertThat(result2.getFavorite()).isEqualTo(Boolean.FALSE);
    }

    @Test
    public void updatePaymentMethodMandateByRemotePaymentMethodId() {

        // Given
        Tenant tenant = getTenant();
        PaymentMethod paymentMethod1 = this.localPaymentMethodRepositoryAdapter.createPaymentMethod(tenant, getPaymentMethod1()).block();
        Map<String, Object> mandate = Map.of("testkey", "testvalue");

        // When
        this.localPaymentMethodRepositoryAdapter.updatePaymentMethodMandateByRemotePaymentMethodId(tenant, paymentMethod1.getRemotePaymentMethodId(), mandate, Instant.now().truncatedTo(ChronoUnit.MICROS)).block();

        // Then
        PaymentMethod result1 = this.localPaymentMethodRepositoryAdapter.findPaymentMethodById(tenant, paymentMethod1.getId()).block();
        assertThat(result1.getMetadata().any().get("mandate")).isEqualTo(mandate);
    }

    private PaymentMethod getPaymentMethod1() {
        PaymentMethod paymentMethod = new PaymentMethod();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        paymentMethod.setCreated(now);
        paymentMethod.setUpdated(now);
        paymentMethod.setId("id-1");
        paymentMethod.setProvider("stripe");
        paymentMethod.setRemotePaymentMethodId("test1");
        paymentMethod.setDetails(new TrialDetails());
        return paymentMethod;
    }

    private PaymentMethod getPaymentMethod2() {
        PaymentMethod paymentMethod = new PaymentMethod();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        paymentMethod.setCreated(now);
        paymentMethod.setUpdated(now);
        paymentMethod.setId("id-2");
        paymentMethod.setProvider("stripe");
        paymentMethod.setRemotePaymentMethodId("test2");
        paymentMethod.setDetails(new TrialDetails());
        return paymentMethod;
    }

    private Tenant getTenant() {
        Tenant tenant = new Tenant();
        tenant.setId("platform-demo-azure");
        return tenant;
    }
}
