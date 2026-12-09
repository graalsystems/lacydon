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

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Les quatre écritures de facturation qui répondaient 501 par le repli du contrat jusqu'au 2026-10-06
 * ({@code feat/501-facturation}) : {@code PATCH} et {@code DELETE /prices/{id}}, {@code PATCH
 * /subscriptions/{id}}, {@code DELETE /invoices/{id}}. Vrai contexte, vraie base, vrai RBAC.
 *
 * <ul>
 *   <li>Toutes sont à l'administrateur de la PLATEFORME : un membre sans affectation ET le Tenant
 *       Administrator reçoivent 403, sur une ligne qui existe comme sur une qui n'existe pas (le
 *       droit avant l'existence : pas d'oracle).</li>
 *   <li>Un prix dont le produit porte de l'usage chez un locataire ABONNÉ (statut non résilié) ne se
 *       supprime pas et ne change pas de produit (400 {@code PRICE_IN_USE}) ; abonnement résilié, il
 *       se supprime.</li>
 *   <li>Une facture PAYÉE ne se supprime pas (400 {@code INVOICE_ALREADY_PAID}) ; une impayée non plus depuis le
 *       2026-10-11 (400 {@code INVOICE_ISSUED}, ADR 0038 : elle s'annule par un avoir) ; avant elle partait
 *       avec ses lignes ; celle d'un autre locataire est introuvable (404).</li>
 *   <li>Le PATCH d'un abonnement écrit vraiment (contact en JSON, statut) et garde son identifiant.</li>
 * </ul>
 * Lignes préfixées {@code fac-}, retirées après chaque test.
 */
class BillingWritesContextTest extends FullContextTest {

    static final MediaType PRICE = MediaType.parseMediaType("application/vnd.graal.systems.v1.price+json");
    static final MediaType SUBSCRIPTION = MediaType.parseMediaType("application/vnd.graal.systems.v1.subscription+json");
    static final MediaType INVOICE = MediaType.parseMediaType("application/vnd.graal.systems.v1.invoice+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");

    static final String A = FullContext.TENANT_A;
    static final String B = FullContext.TENANT_B;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        cleanUp();
        FullContext.sql(
                // deux prix : l'un dont le produit est consommé par A, l'autre libre
                "insert into s_billing.price(id, product_type, product_reference, amount, currency, created, metadata) values "
                        + "('fac-price-used', 'INSTANCE', 'fac-m5.large', 120.00, 'EUR', now(), null), "
                        + "('fac-price-free', 'INSTANCE', 'fac-m5.xlarge', 240.00, 'EUR', now(), null)",
                "insert into s_billing.usage(id, tenant_id, product_type, product_reference, quantity, created, dimensions) values "
                        + "('fac-usage-a', '" + A + "', 'INSTANCE', 'fac-m5.large', 60, now(), '{}')",
                "insert into s_billing.subscription(id, tenant_id, status, company, contact, created, updated, metadata) values "
                        + "('fac-sub-a', '" + A + "', null, '{\"name\":\"Energie SA\"}', "
                        + "'{\"first_name\":\"Alice\",\"email\":\"alice@graal.test\"}', now(), now(), null)",
                "insert into s_billing.invoice(id, tenant_id, total, sub_total, taxes_total, currency, status, start_period, end_period, days_until_due, created, updated) values "
                        + "('fac-inv-paid', '" + A + "', 1440.00, 1200.00, 240.00, 'EUR', 'PAID', now(), now(), now(), now(), now()), "
                        // ADR 0089 : un autre mois que la facture payée — une seule facture non annulée par locataire et par
                        // mois (index invoice_tenant_period_unique).
                        + "('fac-inv-unpaid', '" + A + "', 99.90, 83.25, 16.65, 'EUR', 'UNPAID', now() - interval '40 days', now(), now(), now(), now()), "
                        + "('fac-inv-b', '" + B + "', 10.00, 8.33, 1.67, 'EUR', 'UNPAID', now(), now(), now(), now(), now())",
                "insert into s_billing.invoice_item(id, tenant_id, price, currency, product_type, product_reference, quantity, invoice_id) values "
                        + "('fac-item-1', '" + A + "', 99.90, 'EUR', 'INSTANCE', 'fac-m5.large', 1, 'fac-inv-unpaid'), "
                        + "('fac-item-2', '" + A + "', 1440.00, 'EUR', 'INSTANCE', 'fac-m5.large', 1, 'fac-inv-paid')");
    }

    @AfterEach
    void cleanUp() {
        FullContext.sql(
                "delete from s_billing.invoice_item where id like 'fac-%'",
                "delete from s_billing.invoice where id like 'fac-%'",
                "delete from s_billing.subscription where id like 'fac-%'",
                "delete from s_billing.usage where id like 'fac-%'",
                "delete from s_billing.price where id like 'fac-%'");
    }

    private EntityExchangeResult<String> call(HttpMethod method, String uri, String token, String tenant, MediaType accept, String patch) {
        var spec = this.client.method(method).uri(uri).accept(accept)
                .header("Authorization", "Bearer " + token).header("X-Tenant", tenant);
        return (patch == null ? spec : spec.contentType(PATCH).bodyValue(patch))
                .exchange().expectBody(String.class).returnResult();
    }

    private static String admin() {
        return FullContext.platformAdminToken();
    }

    private static String count(String sql) {
        return FullContext.queryString("select count(*)::text from " + sql);
    }

    @Test
    @DisplayName("un membre sans affectation et le Tenant Administrator : 403 partout, ligne existante ou non, et rien n'est écrit")
    void onlyThePlatformWritesBilling() {
        List<String> violations = new ArrayList<>();
        String patchAmount = "[{\"op\":\"replace\",\"path\":\"/amount/amount\",\"value\":1}]";
        String patchContact = "[{\"op\":\"replace\",\"path\":\"/contact/email\",\"value\":\"intrus@graal.test\"}]";
        for (String subject : new String[]{"sub-c", "sub-a"}) {
            String token = FullContext.userToken(FullContext.REALM_A, subject);
            for (String id : new String[]{"fac-price-free", "fac-inconnu"}) {
                check(violations, subject + " PATCH /prices/" + id, call(HttpMethod.PATCH, "/api/v1/prices/" + id, token, A, PRICE, patchAmount));
                check(violations, subject + " DELETE /prices/" + id, call(HttpMethod.DELETE, "/api/v1/prices/" + id, token, A, PRICE, null));
            }
            for (String id : new String[]{"fac-sub-a", "fac-inconnu"}) {
                check(violations, subject + " PATCH /subscriptions/" + id, call(HttpMethod.PATCH, "/api/v1/subscriptions/" + id, token, A, SUBSCRIPTION, patchContact));
                // corps invalide : toujours 403, jamais 400 (le droit avant la validation)
                check(violations, subject + " PATCH /subscriptions/" + id + " (corps invalide)",
                        call(HttpMethod.PATCH, "/api/v1/subscriptions/" + id, token, A, SUBSCRIPTION, "{\"pas\":\"un patch\"}"));
            }
            for (String id : new String[]{"fac-inv-unpaid", "fac-inconnu"}) {
                check(violations, subject + " DELETE /invoices/" + id, call(HttpMethod.DELETE, "/api/v1/invoices/" + id, token, A, INVOICE, null));
            }
        }
        assertThat(violations).as("écritures de facturation qui ne rendent pas 403").isEmpty();
        assertThat(count("s_billing.price where id like 'fac-%' and amount <> 1")).isEqualTo("2");
        assertThat(count("s_billing.invoice where id like 'fac-inv-%'")).isEqualTo("3");
        assertThat(FullContext.queryString("select contact::jsonb ->> 'email' from s_billing.subscription where id = 'fac-sub-a'"))
                .isEqualTo("alice@graal.test");
    }

    private static void check(List<String> violations, String what, EntityExchangeResult<String> result) {
        if (result.getStatus().value() != 403) {
            violations.add(what + " → " + result.getStatus().value() + " " + result.getResponseBody());
        }
    }

    @Test
    @DisplayName("PATCH /prices : la plateforme change le montant (écrit en base) ; montant négatif, produit en usage ou déjà tarifé : 400 ; identifiant immuable")
    void thePlatformPatchesAPrice() {
        EntityExchangeResult<String> ok = call(HttpMethod.PATCH, "/api/v1/prices/fac-price-free", admin(), FullContext.ADMIN_TENANT, PRICE,
                "[{\"op\":\"replace\",\"path\":\"/amount/amount\",\"value\":250.5}]");
        assertThat(ok.getStatus().value()).as(ok.getResponseBody()).isEqualTo(200);
        assertThat(FullContext.queryString("select amount::text from s_billing.price where id = 'fac-price-free'")).startsWith("250.5");

        // l'identifiant ne se change pas par un PATCH (JsonUtils.DESIGNATION remet la valeur d'avant)
        call(HttpMethod.PATCH, "/api/v1/prices/fac-price-free", admin(), FullContext.ADMIN_TENANT, PRICE,
                "[{\"op\":\"replace\",\"path\":\"/id\",\"value\":\"fac-autre\"}]");
        assertThat(count("s_billing.price where id = 'fac-autre'")).isEqualTo("0");
        assertThat(count("s_billing.price where id = 'fac-price-free'")).isEqualTo("1");
        assertCode(call(HttpMethod.PATCH, "/api/v1/prices/fac-price-free", admin(), FullContext.ADMIN_TENANT, PRICE,
                "[{\"op\":\"replace\",\"path\":\"/amount/amount\",\"value\":-1}]"), 400, "PRICE_INVALID");
        // le produit d'un prix consommé par un locataire abonné ne change pas
        assertCode(call(HttpMethod.PATCH, "/api/v1/prices/fac-price-used", admin(), FullContext.ADMIN_TENANT, PRICE,
                "[{\"op\":\"replace\",\"path\":\"/product_reference\",\"value\":\"fac-autre\"}]"), 400, "PRICE_IN_USE");
        // ni ne rejoint un produit déjà tarifé (CostManager indexe la grille par produit)
        assertCode(call(HttpMethod.PATCH, "/api/v1/prices/fac-price-free", admin(), FullContext.ADMIN_TENANT, PRICE,
                "[{\"op\":\"replace\",\"path\":\"/product_reference\",\"value\":\"fac-m5.large\"}]"), 400, "PRICE_INVALID");
        // mais son MONTANT, oui
        assertThat(call(HttpMethod.PATCH, "/api/v1/prices/fac-price-used", admin(), FullContext.ADMIN_TENANT, PRICE,
                "[{\"op\":\"replace\",\"path\":\"/amount/amount\",\"value\":130}]").getStatus().value()).isEqualTo(200);
        assertThat(FullContext.queryString("select product_reference from s_billing.price where id = 'fac-price-used'")).isEqualTo("fac-m5.large");
        assertThat(call(HttpMethod.PATCH, "/api/v1/prices/fac-inconnu", admin(), FullContext.ADMIN_TENANT, PRICE,
                "[{\"op\":\"replace\",\"path\":\"/amount/amount\",\"value\":1}]").getStatus().value()).isEqualTo(404);
    }

    @Test
    @DisplayName("POST /prices : un second prix pour un produit déjà tarifé → 400 PRICE_INVALID, rien d'écrit ; un produit nouveau → 201")
    void aSecondPriceForTheSameProductIsRefused() {
        EntityExchangeResult<String> duplicate = this.client.post().uri("/api/v1/prices").accept(PRICE).contentType(PRICE)
                .header("Authorization", "Bearer " + admin()).header("X-Tenant", FullContext.ADMIN_TENANT)
                .bodyValue("{\"product_type\":\"INSTANCE\",\"product_reference\":\"fac-m5.large\",\"amount\":{\"amount\":1,\"currency\":\"EUR\"}}")
                .exchange().expectBody(String.class).returnResult();
        assertCode(duplicate, 400, "PRICE_INVALID");
        assertThat(count("s_billing.price where product_reference = 'fac-m5.large'")).isEqualTo("1");

        EntityExchangeResult<String> created = this.client.post().uri("/api/v1/prices").accept(PRICE).contentType(PRICE)
                .header("Authorization", "Bearer " + admin()).header("X-Tenant", FullContext.ADMIN_TENANT)
                .bodyValue("{\"product_type\":\"INSTANCE\",\"product_reference\":\"fac-m5.2xlarge\",\"amount\":{\"amount\":480,\"currency\":\"EUR\"}}")
                .exchange().expectBody(String.class).returnResult();
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        // la ligne créée porte un UUID : on la retire par sa référence
        FullContext.sql("delete from s_billing.price where product_reference = 'fac-m5.2xlarge'");
    }

    @Test
    @DisplayName("DELETE /prices : refusé tant qu'un locataire abonné consomme le produit, accepté une fois l'abonnement résilié ; libre : supprimé")
    void aPriceInUseIsNotDeleted() {
        assertCode(call(HttpMethod.DELETE, "/api/v1/prices/fac-price-used", admin(), FullContext.ADMIN_TENANT, PRICE, null), 400, "PRICE_IN_USE");
        assertThat(count("s_billing.price where id = 'fac-price-used'")).isEqualTo("1");

        assertThat(call(HttpMethod.DELETE, "/api/v1/prices/fac-price-free", admin(), FullContext.ADMIN_TENANT, PRICE, null).getStatus().value())
                .isEqualTo(202);
        assertThat(count("s_billing.price where id = 'fac-price-free'")).isEqualTo("0");
        assertThat(call(HttpMethod.DELETE, "/api/v1/prices/fac-price-free", admin(), FullContext.ADMIN_TENANT, PRICE, null).getStatus().value())
                .as("une seconde fois").isEqualTo(404);

        // l'abonnement de A résilié, par la route elle-même : le prix n'est plus en usage
        EntityExchangeResult<String> cancelled = call(HttpMethod.PATCH, "/api/v1/subscriptions/fac-sub-a", admin(), A, SUBSCRIPTION,
                "[{\"op\":\"add\",\"path\":\"/status\",\"value\":\"CANCELLED\"}]");
        assertThat(cancelled.getStatus().value()).as(cancelled.getResponseBody()).isEqualTo(200);
        assertThat(call(HttpMethod.DELETE, "/api/v1/prices/fac-price-used", admin(), FullContext.ADMIN_TENANT, PRICE, null).getStatus().value())
                .isEqualTo(202);
        assertThat(count("s_billing.price where id = 'fac-price-used'")).isEqualTo("0");
    }

    @Test
    @DisplayName("DELETE /invoices : une facture émise ne se supprime jamais (ADR 0038) — payée → 400, impayée → 400 INVOICE_ISSUED, gardées ; d'un autre locataire → 404")
    void aPaidInvoiceIsNeverDeleted() {
        assertCode(call(HttpMethod.DELETE, "/api/v1/invoices/fac-inv-paid", admin(), A, INVOICE, null), 400, "INVOICE_ALREADY_PAID");
        assertThat(count("s_billing.invoice where id = 'fac-inv-paid'")).isEqualTo("1");
        assertThat(count("s_billing.invoice_item where invoice_id = 'fac-inv-paid'")).isEqualTo("1");

        // L01 vague 2 (2026-10-11) : une impayée ne part plus non plus — elle s'annule par un avoir.
        assertCode(call(HttpMethod.DELETE, "/api/v1/invoices/fac-inv-unpaid", admin(), A, INVOICE, null), 400, "INVOICE_ISSUED");
        assertThat(count("s_billing.invoice where id = 'fac-inv-unpaid'")).isEqualTo("1");
        assertThat(count("s_billing.invoice_item where invoice_id = 'fac-inv-unpaid'")).as("ses lignes").isEqualTo("1");

        // la facture de B, demandée dans le locataire A : introuvable, et intacte
        assertThat(call(HttpMethod.DELETE, "/api/v1/invoices/fac-inv-b", admin(), A, INVOICE, null).getStatus().value()).isEqualTo(404);
        assertThat(count("s_billing.invoice where id = 'fac-inv-b'")).isEqualTo("1");
    }

    @Test
    @DisplayName("PATCH /subscriptions : contact et société écrits (contact en JSON), updated posé ; courriel retiré : 400 ; identifiant immuable ; inconnu ou d'un autre locataire : 404")
    void thePlatformPatchesASubscription() {
        EntityExchangeResult<String> ok = call(HttpMethod.PATCH, "/api/v1/subscriptions/fac-sub-a", admin(), A, SUBSCRIPTION,
                "[{\"op\":\"replace\",\"path\":\"/contact/email\",\"value\":\"compta@energie.test\"},"
                        + "{\"op\":\"replace\",\"path\":\"/company/name\",\"value\":\"Energie SAS\"}]");
        assertThat(ok.getStatus().value()).as(ok.getResponseBody()).isEqualTo(200);
        assertThat(FullContext.queryString("select contact::jsonb ->> 'email' from s_billing.subscription where id = 'fac-sub-a'"))
                .isEqualTo("compta@energie.test");
        assertThat(FullContext.queryString("select contact::jsonb ->> 'first_name' from s_billing.subscription where id = 'fac-sub-a'"))
                .as("le reste du contact est gardé").isEqualTo("Alice");
        assertThat(FullContext.queryString("select company::jsonb ->> 'name' from s_billing.subscription where id = 'fac-sub-a'"))
                .isEqualTo("Energie SAS");

        call(HttpMethod.PATCH, "/api/v1/subscriptions/fac-sub-a", admin(), A, SUBSCRIPTION,
                "[{\"op\":\"replace\",\"path\":\"/id\",\"value\":\"fac-autre\"}]");
        assertThat(count("s_billing.subscription where id = 'fac-autre'")).as("l'identifiant ne se change pas").isEqualTo("0");
        assertCode(call(HttpMethod.PATCH, "/api/v1/subscriptions/fac-sub-a", admin(), A, SUBSCRIPTION,
                "[{\"op\":\"remove\",\"path\":\"/contact/email\"}]"), 400, "SUBSCRIPTION_INVALID");
        assertThat(call(HttpMethod.PATCH, "/api/v1/subscriptions/fac-inconnu", admin(), A, SUBSCRIPTION,
                "[{\"op\":\"replace\",\"path\":\"/contact/email\",\"value\":\"x@graal.test\"}]").getStatus().value()).isEqualTo(404);
        // l'abonnement de A demandé dans B : introuvable
        assertThat(call(HttpMethod.PATCH, "/api/v1/subscriptions/fac-sub-a", admin(), B, SUBSCRIPTION,
                "[{\"op\":\"replace\",\"path\":\"/contact/email\",\"value\":\"x@graal.test\"}]").getStatus().value()).isEqualTo(404);
    }

    private static void assertCode(EntityExchangeResult<String> result, int status, String code) {
        assertThat(result.getStatus().value()).as(result.getResponseBody()).isEqualTo(status);
        assertThat(result.getResponseBody()).contains(code);
    }
}
