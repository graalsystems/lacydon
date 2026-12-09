package graal.systems.app.rbac;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.context.FullContext;
import graal.systems.app.context.FullContextTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * La page « Tarifs » de la console (ADR 0089, facturation à la minute) est ouverte à TOUT membre d'un locataire : un
 * utilisateur SANS aucune affectation, dans un locataire JETABLE créé pour le test (pas {@code graal-admin}, dont tout
 * utilisateur est administrateur de la plateforme), doit
 * <ul>
 *   <li>lire la grille ({@code GET /prices}, 200 — lecture ouverte par décision du 2026-10-05,
 *       {@code rbac/lectures-sans-droit.tsv}) et le catalogue des types d'instance ({@code GET /instance-types}) ;</li>
 *   <li>obtenir une estimation ({@code POST /estimations}, 200) dont chaque montant est la règle de la facture :
 *       prix mensuel ÷ 43 200 × (minutes entamées × instances) — 180 min-instances de C1 à 69,12 €/mois = 0,288 €,
 *       1 440 de N1 à 622,08 € = 20,736 €, total 21,024 € ;</li>
 *   <li>et ne RIEN écrire dans la grille : {@code POST}, {@code PATCH}, {@code DELETE /prices} → 403, ligne intacte.</li>
 * </ul>
 * Lignes préfixées {@code px-}, retirées après chaque test.
 */
class PricingMemberContextTest extends FullContextTest {

    static final MediaType PRICE = MediaType.parseMediaType("application/vnd.graal.systems.v1.price+json");
    static final MediaType ESTIMATION = MediaType.parseMediaType("application/vnd.graal.systems.v1.estimation+json");
    static final MediaType INSTANCE_TYPE = MediaType.parseMediaType("application/vnd.graal.systems.v1.instance-type+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");
    static final ObjectMapper JSON = JsonMapper.builder().build();

    static final String C1 = "px-Standard_Compute_C1_v1";
    static final String N1 = "px-Standard_GPU_N1_v1";

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String tenant = "px-locataire-" + this.suffix;
    private final String realm = "px-realm-" + this.suffix;
    private final String subject = "px-sub-" + this.suffix;

    @BeforeEach
    void seed() {
        cleanUp();
        FullContext.sql(
                "insert into s_tenant.tenant(id, type, name, realm, sku, email, description, metadata, created, updated) values "
                        + "('" + this.tenant + "', 'standard', 'Locataire jetable', '" + this.realm + "', 'free', 'px@graal.test', "
                        + "'page Tarifs', '{}', now(), now())",
                // Un membre du locataire, SANS aucune affectation (ni Tenant Administrator, ni lecteur de projet).
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('px-user-" + this.suffix + "', '" + this.tenant + "', '" + this.subject + "', 'membre', '***************', "
                        + "'membre@graal.test', false, now(), now())",
                // Deux lignes de la grille SaaS (dev/billing/grille-saas.csv), sous des références propres au test.
                "insert into s_billing.price(id, product_type, product_reference, amount, currency, created, metadata) values "
                        + "('px-price-c1', 'INSTANCE', '" + C1 + "', 69.12, 'EUR', now(), null), "
                        + "('px-price-n1', 'INSTANCE', '" + N1 + "', 622.08, 'EUR', now(), null)",
                // Issue tranibor-agents#104 : un type tarifé (C1) et un type sans prix, pour price_per_minute.
                "insert into s_system.instance_type(id, cpus, family, generation, gpus, gpu_memory, memory, storage) values "
                        + "('" + C1 + "', 2, 'px', 1, 0, null, '8192MB', '20480MB'), "
                        + "('px-unpriced', 2, 'px', 1, 0, null, '8192MB', '20480MB')");
    }

    @AfterEach
    void cleanUp() {
        FullContext.sql(
                "delete from s_billing.price where id like 'px-%'",
                "delete from s_system.instance_type where id like 'px-%'",
                "delete from s_iam.\"user\" where id like 'px-user-%'",
                "delete from s_tenant.tenant where id like 'px-locataire-%'");
    }

    private EntityExchangeResult<String> call(HttpMethod method, String uri, MediaType accept, MediaType contentType, String body) {
        var spec = this.client.method(method).uri(uri).accept(accept)
                .header("Authorization", "Bearer " + FullContext.userToken(this.realm, this.subject))
                .header("X-Tenant", this.tenant);
        return (body == null ? spec : spec.contentType(contentType).bodyValue(body))
                .exchange().expectBody(String.class).returnResult();
    }

    private static JsonNode json(EntityExchangeResult<String> result) {
        return JSON.readTree(result.getResponseBody() == null ? "{}" : result.getResponseBody());
    }

    private static BigDecimal decimal(JsonNode node) {
        return new BigDecimal(node.asString());
    }

    @Test
    @DisplayName("membre sans affectation d'un locataire jetable : lit la grille et le catalogue (200)")
    void anOrdinaryMemberReadsTheGrid() {
        EntityExchangeResult<String> prices = call(HttpMethod.GET, "/api/v1/prices", PRICE, null, null);
        assertThat(prices.getStatus().value()).as("GET /prices : %s", prices.getResponseBody()).isEqualTo(200);
        JsonNode grid = json(prices);
        BigDecimal c1 = null;
        for (JsonNode price : grid) {
            if (C1.equals(price.get("product_reference").asString())) {
                c1 = decimal(price.get("amount").get("amount"));
                assertThat(price.get("product_type").asString()).isEqualTo("INSTANCE");
                assertThat(price.get("amount").get("currency").asString()).isEqualTo("EUR");
            }
        }
        assertThat(c1).as("le prix mensuel de C1 dans la grille lue").isEqualByComparingTo("69.12");

        EntityExchangeResult<String> types = call(HttpMethod.GET, "/api/v1/instance-types", INSTANCE_TYPE, null, null);
        assertThat(types.getStatus().value()).as("GET /instance-types : %s", types.getResponseBody()).isEqualTo(200);
        // Issue tranibor-agents#104 : le prix à la minute du garde-fou de dépense, 69,12 ÷ 43 200 = 0,0016 EUR HT ;
        // un type sans prix dans la grille n'en porte aucun (ni devise).
        JsonNode priced = null;
        JsonNode unpriced = null;
        for (JsonNode type : json(types)) {
            if (C1.equals(type.get("id").asString())) {
                priced = type;
            } else if ("px-unpriced".equals(type.get("id").asString())) {
                unpriced = type;
            }
        }
        assertThat(priced).as("le type tarifé dans GET /instance-types").isNotNull();
        assertThat(decimal(priced.get("price_per_minute"))).isEqualByComparingTo("0.0016");
        assertThat(priced.get("price_currency").asString()).isEqualTo("EUR");
        assertThat(unpriced).as("le type sans prix dans GET /instance-types").isNotNull();
        assertThat(unpriced.has("price_per_minute")).isFalse();
        assertThat(unpriced.has("price_currency")).isFalse();

        EntityExchangeResult<String> one = call(HttpMethod.GET, "/api/v1/instance-types/" + C1, INSTANCE_TYPE, null, null);
        assertThat(one.getStatus().value()).as("GET /instance-types/{id} : %s", one.getResponseBody()).isEqualTo(200);
        assertThat(decimal(json(one).get("price_per_minute"))).isEqualByComparingTo("0.0016");
    }

    @Test
    @DisplayName("membre sans affectation : POST /estimations rend la règle de la facture — mensuel ÷ 43 200 × minutes × instances")
    void anOrdinaryMemberEstimatesWithTheInvoiceRule() {
        // Ce qu'envoie la calculatrice (pricing-model.ts#toEstimationRequest) : une requête par charge, quantité =
        // minutes entamées × instances. C1 : 2 instances × 90 min ; N1 : 1 instance × 1 jour.
        String body = "{\"requests\":["
                + "{\"name\":\"charge-1\",\"product_type\":\"INSTANCE\",\"product_reference\":\"" + C1 + "\",\"quantity\":180},"
                + "{\"name\":\"charge-2\",\"product_type\":\"INSTANCE\",\"product_reference\":\"" + N1 + "\",\"quantity\":1440}]}";
        EntityExchangeResult<String> result = call(HttpMethod.POST, "/api/v1/estimations", ESTIMATION, ESTIMATION, body);
        assertThat(result.getStatus().value()).as("POST /estimations : %s", result.getResponseBody()).isEqualTo(200);
        JsonNode estimation = json(result);
        JsonNode requests = estimation.get("requests");
        assertThat(requests.size()).isEqualTo(2);
        assertThat(requests.get(0).get("name").asString()).as("le nom de la ligne revient (la console s'y retrouve)")
                .isEqualTo("charge-1");
        // La règle, écrite ici en clair : 69,12 ÷ 43 200 = 0,0016 €/min × 180 = 0,288 € ; 622,08 ÷ 43 200 = 0,0144 × 1 440.
        BigDecimal minutesInMonth = BigDecimal.valueOf(30 * 24 * 60);
        assertThat(decimal(requests.get(0).get("amount")))
                .isEqualByComparingTo(new BigDecimal("69.12").divide(minutesInMonth).multiply(BigDecimal.valueOf(180)))
                .isEqualByComparingTo("0.288");
        assertThat(decimal(requests.get(1).get("amount"))).isEqualByComparingTo("20.736");
        assertThat(decimal(estimation.get("amount"))).isEqualByComparingTo("21.024");
        assertThat(estimation.get("currency").asString()).isEqualTo("EUR");
    }

    @Test
    @DisplayName("membre sans affectation : n'écrit pas la grille — POST, PATCH, DELETE /prices → 403, rien d'écrit")
    void anOrdinaryMemberDoesNotWriteTheGrid() {
        EntityExchangeResult<String> create = call(HttpMethod.POST, "/api/v1/prices", PRICE, PRICE,
                "{\"product_type\":\"INSTANCE\",\"product_reference\":\"px-intrus\",\"amount\":{\"amount\":1,\"currency\":\"EUR\"}}");
        assertThat(create.getStatus().value()).as("POST /prices : %s", create.getResponseBody()).isEqualTo(403);
        EntityExchangeResult<String> patch = call(HttpMethod.PATCH, "/api/v1/prices/px-price-c1", PRICE, PATCH,
                "[{\"op\":\"replace\",\"path\":\"/amount/amount\",\"value\":1}]");
        assertThat(patch.getStatus().value()).as("PATCH /prices/{id} : %s", patch.getResponseBody()).isEqualTo(403);
        EntityExchangeResult<String> delete = call(HttpMethod.DELETE, "/api/v1/prices/px-price-c1", PRICE, null, null);
        assertThat(delete.getStatus().value()).as("DELETE /prices/{id} : %s", delete.getResponseBody()).isEqualTo(403);

        assertThat(FullContext.queryString("select count(*)::text from s_billing.price where product_reference = 'px-intrus'"))
                .isEqualTo("0");
        assertThat(FullContext.queryString("select count(*)::text from s_billing.price where id = 'px-price-c1' and amount = 69.12"))
                .as("prix intact").isEqualTo("1");
    }
}
