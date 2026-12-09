// SPDX-License-Identifier: Apache-2.0
package graal.systems.billing.jdbc;

import org.springframework.test.context.ActiveProfiles;
import com.ninja_squad.dbsetup.DbSetup;
import com.ninja_squad.dbsetup.DbSetupTracker;
import com.ninja_squad.dbsetup.destination.Destination;
import com.ninja_squad.dbsetup.operation.CompositeOperation;
import graal.systems.billing.Constants;
import graal.systems.billing.Price;
import graal.systems.billing.adapter.PriceRepositoryAdapter;
import graal.systems.core.ProductType;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import javax.money.Monetary;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static com.ninja_squad.dbsetup.Operations.deleteAllFrom;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * `createPrice` insérait une colonne `tenant_id` absente de `s_billing.price` et liait l'enum
 * `ProductType` telle quelle : tout `POST /prices` finissait en 500 (mesuré le 2026-09-28).
 */
@ActiveProfiles("jdbc-billing-test")
@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(classes = RepositoryTestConfiguration.class)
public class R2DbcPriceRepositoryAdapterImplIntegrationTests {

    private static final DbSetupTracker TRACKER = new DbSetupTracker();

    @Autowired
    private Destination destination;

    @Autowired
    private PriceRepositoryAdapter priceRepositoryAdapter;

    @BeforeEach
    public void init() {
        TRACKER.launchIfNecessary(new DbSetup(this.destination, CompositeOperation.sequenceOf(deleteAllFrom("s_billing.price"))));
    }

    @Test
    public void unPrixCreeSeRelitAvecSonTypeEtSonMontant() {
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        Price price = new Price();
        price.setId("prix-d0");
        price.setCreated(Instant.now().truncatedTo(ChronoUnit.MICROS));
        price.setProductType(ProductType.INSTANCE);
        price.setProductReference("Standard_Development_D0_v1");
        price.setAmount(Monetary.getDefaultAmountFactory()
                .setCurrency("EUR")
                .setNumber(new BigDecimal("7"))
                .setContext(Constants.DEFAULT_MONETARY_CONTEXT)
                .create());

        this.priceRepositoryAdapter.createPrice(tenant, price).block();
        Price relu = this.priceRepositoryAdapter.findPriceById(tenant, "prix-d0").block();

        assertThat(relu).isNotNull();
        assertThat(relu.getProductType()).isEqualTo(ProductType.INSTANCE);
        assertThat(relu.getProductReference()).isEqualTo("Standard_Development_D0_v1");
        assertThat(relu.getAmount().getNumber().numberValue(BigDecimal.class)).isEqualByComparingTo("7");
        assertThat(relu.getAmount().getCurrency().getCurrencyCode()).isEqualTo("EUR");
    }
}
