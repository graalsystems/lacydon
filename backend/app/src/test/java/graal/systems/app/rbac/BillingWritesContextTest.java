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
 * The four billing writes that answered 501 through the contract fallback until 2026-10-06
 * ({@code feat/501-billing}): {@code PATCH} and {@code DELETE /prices/{id}}, {@code PATCH
 * /subscriptions/{id}}, {@code DELETE /invoices/{id}}. Real context, real database, real RBAC.
 *
 * <ul>
 *   <li>All belong to the PLATFORM administrator: a member without assignment AND the Tenant
 *       Administrator receive 403, on a row that exists as on one that does not (the
 *       permission before existence: no oracle).</li>
 *   <li>A price whose product carries usage at a SUBSCRIBED tenant (status not terminated) cannot be
 *       deleted and does not change product (400 {@code PRICE_IN_USE}); once the subscription is terminated,
 *       it can be deleted.</li>
 *   <li>A PAID invoice cannot be deleted (400 {@code INVOICE_ALREADY_PAID}); an unpaid one cannot either since
 *       2026-10-11 (400 {@code INVOICE_ISSUED}, ADR 0038: it is canceled by a credit note); before, it was
 *       removed with its lines; another tenant's one cannot be found (404).</li>
 *   <li>The PATCH of a subscription really writes (contact as JSON, status) and keeps its identifier.</li>
 * </ul>
 * Rows prefixed {@code fac-}, removed after each test.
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
                // two prices: one whose product is consumed by A, the other free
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
                        // ADR 0089: another month than the paid invoice — only one non-canceled invoice per tenant and per
                        // month (index invoice_tenant_period_unique).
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
    @DisplayName("a member without an assignment and the Tenant Administrator: 403 everywhere, existing row or not, and nothing is written")
    void onlyThePlatformWritesBilling() {
        List<String> violations = new ArrayList<>();
        String patchAmount = "[{\"op\":\"replace\",\"path\":\"/amount/amount\",\"value\":1}]";
        String patchContact = "[{\"op\":\"replace\",\"path\":\"/contact/email\",\"value\":\"intrus@graal.test\"}]";
        for (String subject : new String[]{"sub-c", "sub-a"}) {
            String token = FullContext.userToken(FullContext.REALM_A, subject);
            for (String id : new String[]{"fac-price-free", "fac-unknown"}) {
                check(violations, subject + " PATCH /prices/" + id, call(HttpMethod.PATCH, "/api/v1/prices/" + id, token, A, PRICE, patchAmount));
                check(violations, subject + " DELETE /prices/" + id, call(HttpMethod.DELETE, "/api/v1/prices/" + id, token, A, PRICE, null));
            }
            for (String id : new String[]{"fac-sub-a", "fac-unknown"}) {
                check(violations, subject + " PATCH /subscriptions/" + id, call(HttpMethod.PATCH, "/api/v1/subscriptions/" + id, token, A, SUBSCRIPTION, patchContact));
                // invalid body: still 403, never 400 (the permission before validation)
                check(violations, subject + " PATCH /subscriptions/" + id + " (invalid body)",
                        call(HttpMethod.PATCH, "/api/v1/subscriptions/" + id, token, A, SUBSCRIPTION, "{\"not\":\"a patch\"}"));
            }
            for (String id : new String[]{"fac-inv-unpaid", "fac-unknown"}) {
                check(violations, subject + " DELETE /invoices/" + id, call(HttpMethod.DELETE, "/api/v1/invoices/" + id, token, A, INVOICE, null));
            }
        }
        assertThat(violations).as("billing writes that do not return 403").isEmpty();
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
    @DisplayName("PATCH /prices: the platform changes the amount (written to the database); negative amount, product in use or already priced: 400; identifier immutable")
    void thePlatformPatchesAPrice() {
        EntityExchangeResult<String> ok = call(HttpMethod.PATCH, "/api/v1/prices/fac-price-free", admin(), FullContext.ADMIN_TENANT, PRICE,
                "[{\"op\":\"replace\",\"path\":\"/amount/amount\",\"value\":250.5}]");
        assertThat(ok.getStatus().value()).as(ok.getResponseBody()).isEqualTo(200);
        assertThat(FullContext.queryString("select amount::text from s_billing.price where id = 'fac-price-free'")).startsWith("250.5");

        // the identifier cannot be changed by a PATCH (JsonUtils.DESIGNATION restores the previous value)
        call(HttpMethod.PATCH, "/api/v1/prices/fac-price-free", admin(), FullContext.ADMIN_TENANT, PRICE,
                "[{\"op\":\"replace\",\"path\":\"/id\",\"value\":\"fac-other\"}]");
        assertThat(count("s_billing.price where id = 'fac-other'")).isEqualTo("0");
        assertThat(count("s_billing.price where id = 'fac-price-free'")).isEqualTo("1");
        assertCode(call(HttpMethod.PATCH, "/api/v1/prices/fac-price-free", admin(), FullContext.ADMIN_TENANT, PRICE,
                "[{\"op\":\"replace\",\"path\":\"/amount/amount\",\"value\":-1}]"), 400, "PRICE_INVALID");
        // the product of a price consumed by a subscribed tenant does not change
        assertCode(call(HttpMethod.PATCH, "/api/v1/prices/fac-price-used", admin(), FullContext.ADMIN_TENANT, PRICE,
                "[{\"op\":\"replace\",\"path\":\"/product_reference\",\"value\":\"fac-other\"}]"), 400, "PRICE_IN_USE");
        // nor does it join a product already priced (CostManager indexes the price list by product)
        assertCode(call(HttpMethod.PATCH, "/api/v1/prices/fac-price-free", admin(), FullContext.ADMIN_TENANT, PRICE,
                "[{\"op\":\"replace\",\"path\":\"/product_reference\",\"value\":\"fac-m5.large\"}]"), 400, "PRICE_INVALID");
        // but its AMOUNT, yes
        assertThat(call(HttpMethod.PATCH, "/api/v1/prices/fac-price-used", admin(), FullContext.ADMIN_TENANT, PRICE,
                "[{\"op\":\"replace\",\"path\":\"/amount/amount\",\"value\":130}]").getStatus().value()).isEqualTo(200);
        assertThat(FullContext.queryString("select product_reference from s_billing.price where id = 'fac-price-used'")).isEqualTo("fac-m5.large");
        assertThat(call(HttpMethod.PATCH, "/api/v1/prices/fac-unknown", admin(), FullContext.ADMIN_TENANT, PRICE,
                "[{\"op\":\"replace\",\"path\":\"/amount/amount\",\"value\":1}]").getStatus().value()).isEqualTo(404);
    }

    @Test
    @DisplayName("POST /prices: a second price for an already priced product → 400 PRICE_INVALID, nothing written; a new product → 201")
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
        // the created row carries a UUID: we remove it by its reference
        FullContext.sql("delete from s_billing.price where product_reference = 'fac-m5.2xlarge'");
    }

    @Test
    @DisplayName("DELETE /prices: refused while a subscribed tenant consumes the product, accepted once the subscription is cancelled; free: deleted")
    void aPriceInUseIsNotDeleted() {
        assertCode(call(HttpMethod.DELETE, "/api/v1/prices/fac-price-used", admin(), FullContext.ADMIN_TENANT, PRICE, null), 400, "PRICE_IN_USE");
        assertThat(count("s_billing.price where id = 'fac-price-used'")).isEqualTo("1");

        assertThat(call(HttpMethod.DELETE, "/api/v1/prices/fac-price-free", admin(), FullContext.ADMIN_TENANT, PRICE, null).getStatus().value())
                .isEqualTo(202);
        assertThat(count("s_billing.price where id = 'fac-price-free'")).isEqualTo("0");
        assertThat(call(HttpMethod.DELETE, "/api/v1/prices/fac-price-free", admin(), FullContext.ADMIN_TENANT, PRICE, null).getStatus().value())
                .as("a second time").isEqualTo(404);

        // A's subscription terminated, through the route itself: the price is no longer in use
        EntityExchangeResult<String> cancelled = call(HttpMethod.PATCH, "/api/v1/subscriptions/fac-sub-a", admin(), A, SUBSCRIPTION,
                "[{\"op\":\"add\",\"path\":\"/status\",\"value\":\"CANCELLED\"}]");
        assertThat(cancelled.getStatus().value()).as(cancelled.getResponseBody()).isEqualTo(200);
        assertThat(call(HttpMethod.DELETE, "/api/v1/prices/fac-price-used", admin(), FullContext.ADMIN_TENANT, PRICE, null).getStatus().value())
                .isEqualTo(202);
        assertThat(count("s_billing.price where id = 'fac-price-used'")).isEqualTo("0");
    }

    @Test
    @DisplayName("DELETE /invoices: an issued invoice is never deleted (ADR 0038) — paid → 400, unpaid → 400 INVOICE_ISSUED, kept; of another tenant → 404")
    void aPaidInvoiceIsNeverDeleted() {
        assertCode(call(HttpMethod.DELETE, "/api/v1/invoices/fac-inv-paid", admin(), A, INVOICE, null), 400, "INVOICE_ALREADY_PAID");
        assertThat(count("s_billing.invoice where id = 'fac-inv-paid'")).isEqualTo("1");
        assertThat(count("s_billing.invoice_item where invoice_id = 'fac-inv-paid'")).isEqualTo("1");

        // L01 wave 2 (2026-10-11): an unpaid one is no longer removed either — it is canceled by a credit note.
        assertCode(call(HttpMethod.DELETE, "/api/v1/invoices/fac-inv-unpaid", admin(), A, INVOICE, null), 400, "INVOICE_ISSUED");
        assertThat(count("s_billing.invoice where id = 'fac-inv-unpaid'")).isEqualTo("1");
        assertThat(count("s_billing.invoice_item where invoice_id = 'fac-inv-unpaid'")).as("its lines").isEqualTo("1");

        // B's invoice, requested in tenant A: not found, and intact
        assertThat(call(HttpMethod.DELETE, "/api/v1/invoices/fac-inv-b", admin(), A, INVOICE, null).getStatus().value()).isEqualTo(404);
        assertThat(count("s_billing.invoice where id = 'fac-inv-b'")).isEqualTo("1");
    }

    @Test
    @DisplayName("PATCH /subscriptions: contact and company written (contact as JSON), updated set; email removed: 400; identifier immutable; unknown or of another tenant: 404")
    void thePlatformPatchesASubscription() {
        EntityExchangeResult<String> ok = call(HttpMethod.PATCH, "/api/v1/subscriptions/fac-sub-a", admin(), A, SUBSCRIPTION,
                "[{\"op\":\"replace\",\"path\":\"/contact/email\",\"value\":\"accounting@energie.test\"},"
                        + "{\"op\":\"replace\",\"path\":\"/company/name\",\"value\":\"Energie SAS\"}]");
        assertThat(ok.getStatus().value()).as(ok.getResponseBody()).isEqualTo(200);
        assertThat(FullContext.queryString("select contact::jsonb ->> 'email' from s_billing.subscription where id = 'fac-sub-a'"))
                .isEqualTo("accounting@energie.test");
        assertThat(FullContext.queryString("select contact::jsonb ->> 'first_name' from s_billing.subscription where id = 'fac-sub-a'"))
                .as("the rest of the contact is kept").isEqualTo("Alice");
        assertThat(FullContext.queryString("select company::jsonb ->> 'name' from s_billing.subscription where id = 'fac-sub-a'"))
                .isEqualTo("Energie SAS");

        call(HttpMethod.PATCH, "/api/v1/subscriptions/fac-sub-a", admin(), A, SUBSCRIPTION,
                "[{\"op\":\"replace\",\"path\":\"/id\",\"value\":\"fac-other\"}]");
        assertThat(count("s_billing.subscription where id = 'fac-other'")).as("the identifier cannot be changed").isEqualTo("0");
        assertCode(call(HttpMethod.PATCH, "/api/v1/subscriptions/fac-sub-a", admin(), A, SUBSCRIPTION,
                "[{\"op\":\"remove\",\"path\":\"/contact/email\"}]"), 400, "SUBSCRIPTION_INVALID");
        assertThat(call(HttpMethod.PATCH, "/api/v1/subscriptions/fac-unknown", admin(), A, SUBSCRIPTION,
                "[{\"op\":\"replace\",\"path\":\"/contact/email\",\"value\":\"x@graal.test\"}]").getStatus().value()).isEqualTo(404);
        // A's subscription requested in B: not found
        assertThat(call(HttpMethod.PATCH, "/api/v1/subscriptions/fac-sub-a", admin(), B, SUBSCRIPTION,
                "[{\"op\":\"replace\",\"path\":\"/contact/email\",\"value\":\"x@graal.test\"}]").getStatus().value()).isEqualTo(404);
    }

    private static void assertCode(EntityExchangeResult<String> result, int status, String code) {
        assertThat(result.getStatus().value()).as(result.getResponseBody()).isEqualTo(status);
        assertThat(result.getResponseBody()).contains(code);
    }
}
