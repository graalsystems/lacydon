package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.adapter.UsageRepositoryAdapter;
import graal.systems.billing.port.PriceManagerInputPort;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;

/** Le calcul des coûts ({@code GET /costs}) à partir des usages et des prix. */
class CostManagerTest {

    static final Instant FROM = Instant.parse("2026-10-01T00:00:00Z");
    static final Instant TO = Instant.parse("2026-10-31T23:59:59Z");

    UsageRepositoryAdapter usages;
    PriceManagerInputPort prices;
    CostManager manager;
    Tenant tenant;

    @BeforeEach
    void setUp() {
        this.usages = Mockito.mock(UsageRepositoryAdapter.class);
        this.prices = Mockito.mock(PriceManagerInputPort.class);
        RbacService rbac = Mockito.mock(RbacService.class);
        Mockito.when(rbac.doIfAnyPermissions(any(), anyList(), Mockito.<Mono<Object>>any())).thenAnswer(call -> call.getArgument(2));
        this.manager = new CostManager(this.prices, this.usages, () -> TO, rbac,
                Mockito.mock(graal.systems.billing.adapter.ResourceMeasureAdapter.class));
        this.tenant = new Tenant();
        this.tenant.setId("t");
        Mockito.when(this.prices.findPrices(this.tenant)).thenReturn(Flux.empty());
        Mockito.when(this.usages.getUsageFor(eq(this.tenant), any(), any(), any())).thenReturn(Mono.just(List.of()));
    }

    static graal.systems.billing.Price price(graal.systems.core.ProductType type, String reference, String amount) {
        graal.systems.billing.Price price = new graal.systems.billing.Price();
        price.setProductType(type);
        price.setProductReference(reference);
        price.setAmount(javax.money.Monetary.getDefaultAmountFactory().setCurrency(graal.systems.billing.Constants.DEFAULT_CURRENCY)
                .setNumber(new java.math.BigDecimal(amount)).setContext(graal.systems.billing.Constants.DEFAULT_MONETARY_CONTEXT).create());
        return price;
    }

    static graal.systems.billing.UsageForTypeAndReference usage(graal.systems.core.ProductType type, String reference, String quantity) {
        graal.systems.billing.UsageForTypeAndReference usage = new graal.systems.billing.UsageForTypeAndReference();
        usage.setProductType(type);
        usage.setProductReference(reference);
        usage.setTotal(new java.math.BigDecimal(quantity));
        usage.setUsage(List.of(new java.math.BigDecimal(quantity)));
        usage.setPeriod(List.of(FROM));
        return usage;
    }

    @Test
    @DisplayName("un usage SUPPORT tarifé se compte à son prix unitaire, comme sur la facture (avant : IllegalStateException, GET /costs en 500)")
    void supportUsageIsCostedLikeOnTheInvoice() {
        Mockito.when(this.prices.findPrices(this.tenant)).thenReturn(Flux.just(
                price(graal.systems.core.ProductType.SUPPORT, "premium", "150"),
                price(graal.systems.core.ProductType.INSTANCE, "small", "432")));
        List<graal.systems.billing.UsageForTypeAndReference> found = List.of(
                usage(graal.systems.core.ProductType.SUPPORT, "premium", "2"),
                usage(graal.systems.core.ProductType.INSTANCE, "small", "100"));
        Mockito.when(this.usages.getUsageFor(eq(this.tenant), any(), any(), any())).thenReturn(Mono.just(found));

        graal.systems.core.CostStats stats = this.manager.getCostsForTenant(this.tenant, FROM, TO).block();

        // 2 × 150 € + 100 min × 432 €/43 200 min = 300 + 1 = 301 €
        org.assertj.core.api.Assertions.assertThat(stats.getTotal().getNumber().numberValueExact(java.math.BigDecimal.class))
                .isEqualByComparingTo("301");
        org.assertj.core.api.Assertions.assertThat(stats.getByType()).containsKeys("SUPPORT", "INSTANCE");
        org.assertj.core.api.Assertions.assertThat(stats.getByType().get("SUPPORT")).isEqualByComparingTo("300");
        // Le même calcul que la facture, ligne par ligne.
        java.util.List<graal.systems.billing.InvoiceItem> items = new java.util.ArrayList<>();
        javax.money.MonetaryAmount invoiced = InvoiceManager.items(found, java.util.Map.of(
                reactor.util.function.Tuples.of(graal.systems.core.ProductType.SUPPORT, "premium"), price(graal.systems.core.ProductType.SUPPORT, "premium", "150"),
                reactor.util.function.Tuples.of(graal.systems.core.ProductType.INSTANCE, "small"), price(graal.systems.core.ProductType.INSTANCE, "small", "432")), items);
        org.assertj.core.api.Assertions.assertThat(invoiced.getNumber().numberValueExact(java.math.BigDecimal.class)).isEqualByComparingTo("301");
    }

    @Test
    @DisplayName("POST /estimations (calculatrice de la page « Tarifs ») : chaque demande vaut la ligne de facture du même usage, au centime près")
    void anEstimationIsTheInvoiceRule() {
        // La grille SaaS (dev/billing/grille-saas.csv) : C1 69,12 €/mois (0,0016 €/min), N1 622,08 €/mois (0,0144 €/min).
        graal.systems.billing.Price c1 = price(graal.systems.core.ProductType.INSTANCE, "Standard_Compute_C1_v1", "69.12");
        graal.systems.billing.Price n1 = price(graal.systems.core.ProductType.INSTANCE, "Standard_GPU_N1_v1", "622.08");
        Mockito.when(this.prices.findPrices(this.tenant)).thenReturn(Flux.just(c1, n1));
        graal.systems.billing.Estimation estimation = new graal.systems.billing.Estimation();
        estimation.setRequests(new java.util.ArrayList<>(List.of(
                request("charge-1", "Standard_Compute_C1_v1", "180"),     // 2 instances × 90 min
                request("charge-2", "Standard_GPU_N1_v1", "1440"),        // 1 instance × 1 jour
                request("charge-3", "Standard_Inconnu_X1", "60"))));      // hors grille : 0, comme le coût et la facture

        graal.systems.billing.Estimation result = this.manager.getEstimation(this.tenant, estimation).block();

        org.assertj.core.api.Assertions.assertThat(result.getRequests()).extracting(graal.systems.billing.Request::getName)
                .containsExactly("charge-1", "charge-2", "charge-3");
        org.assertj.core.api.Assertions.assertThat(result.getRequests().get(0).getAmount()).isEqualByComparingTo("0.288");
        org.assertj.core.api.Assertions.assertThat(result.getRequests().get(1).getAmount()).isEqualByComparingTo("20.736");
        org.assertj.core.api.Assertions.assertThat(result.getRequests().get(2).getAmount()).isEqualByComparingTo("0");
        org.assertj.core.api.Assertions.assertThat(result.getAmount()).isEqualByComparingTo("21.024");
        org.assertj.core.api.Assertions.assertThat(result.getCurrency()).isEqualTo("EUR");

        // La facture du même usage (InvoiceManager.items) : mêmes montants, arrondis au centime ligne par ligne.
        java.util.List<graal.systems.billing.InvoiceItem> items = new java.util.ArrayList<>();
        javax.money.MonetaryAmount invoiced = InvoiceManager.items(
                List.of(usage(graal.systems.core.ProductType.INSTANCE, "Standard_Compute_C1_v1", "180"),
                        usage(graal.systems.core.ProductType.INSTANCE, "Standard_GPU_N1_v1", "1440")),
                Map.of(reactor.util.function.Tuples.of(graal.systems.core.ProductType.INSTANCE, "Standard_Compute_C1_v1"), c1,
                        reactor.util.function.Tuples.of(graal.systems.core.ProductType.INSTANCE, "Standard_GPU_N1_v1"), n1),
                items);
        for (int i = 0; i < items.size(); i++) {
            org.assertj.core.api.Assertions.assertThat(items.get(i).getTotal().getNumber().numberValueExact(java.math.BigDecimal.class))
                    .as("ligne de facture %s", items.get(i).getProductReference())
                    .isEqualByComparingTo(result.getRequests().get(i).getAmount().setScale(2, java.math.RoundingMode.HALF_UP));
        }
        org.assertj.core.api.Assertions.assertThat(invoiced.getNumber().numberValueExact(java.math.BigDecimal.class))
                .isEqualByComparingTo("21.03"); // 0,29 + 20,74
    }

    static graal.systems.billing.Request request(String name, String reference, String quantity) {
        graal.systems.billing.Request request = new graal.systems.billing.Request();
        request.setName(name);
        request.setProductType(graal.systems.core.ProductType.INSTANCE);
        request.setProductReference(reference);
        request.setQuantity(new java.math.BigDecimal(quantity));
        return request;
    }

    @Test
    @DisplayName("coûts d'un run de workflow : filtrés sur workflow_run_id (l'usage d'un run d'étape porte run_id = son run de JOB)")
    void workflowRunCostsFilterOnTheWorkflowRun() {
        this.manager.getCostsForWorkflowRun(this.tenant, "wf-1", "wr-1", FROM, TO).block();
        this.manager.getCostsForWorkflow(this.tenant, "wf-1", FROM, TO).block();

        Mockito.verify(this.usages).getUsageFor(this.tenant, Map.of("workflow_id", "wf-1", "workflow_run_id", "wr-1"), FROM, TO);
        Mockito.verify(this.usages).getUsageFor(this.tenant, Map.of("workflow_id", "wf-1"), FROM, TO);
    }
}
