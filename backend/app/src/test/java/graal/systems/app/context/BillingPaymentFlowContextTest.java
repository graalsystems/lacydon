package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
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

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Billing end to end, WITHOUT an external service (lot L01, 2026-10-10, ADR 0036 and 0037): real
 * context, real database, real RBAC, manual payment provider (Stripe is not configured).
 *
 * <ol>
 *   <li>{@code GET /stripe/public-key}: the {@code manual} provider (no more 501);</li>
 *   <li>{@code POST /stripe/create-setup-intent}: 403 without permission, a mandate reference for the Tenant
 *       Administrator;</li>
 *   <li>{@code POST /paymentmethods} SEPA under that mandate: 201, IBAN masked in the response and SEALED in
 *       the database, proof of consent ({@code X-Real-IP}, browser); the same reference cannot be signed twice,
 *       nor by another tenant;</li>
 *   <li>{@code POST /invoices?month=} by the platform administrator: sequence number, totals,
 *       PDF reread at download (number and amount); a second invoice for the month is refused;</li>
 *   <li>{@code POST /transactions}: 403 without permission, {@code pending} with the payment reference for the
 *       Tenant Administrator; {@code PATCH /transactions/{id}}: 403 for them, {@code succeeded} for the
 *       platform, invoice {@code PAID}, a second settlement refused;</li>
 *   <li>{@code POST /stripe/webhook}: 501 {@code billing.stripe} without Stripe.</li>
 * </ol>
 * Rows prefixed {@code l01-} or found by the returned identifiers, removed after each test.
 */
class BillingPaymentFlowContextTest extends FullContextTest {

    static final MediaType PAYMENT_METHOD = MediaType.parseMediaType("application/vnd.graal.systems.v1.paymentmethod+json");
    static final MediaType INVOICE = MediaType.parseMediaType("application/vnd.graal.systems.v1.invoice+json");
    static final MediaType TRANSACTION = MediaType.parseMediaType("application/vnd.graal.systems.v1.transaction+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json;charset=UTF-8");
    static final String A = FullContext.TENANT_A;
    static final String B = FullContext.TENANT_B;
    static final String IBAN = "FR7630006000011234567890189";
    static final ObjectMapper JSON = JsonMapper.builder().build();

    private final List<String> paymentMethods = new ArrayList<>();
    private final List<String> mandates = new ArrayList<>();
    private final List<String> invoices = new ArrayList<>();
    private final List<String> transactions = new ArrayList<>();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        cleanUp();
        FullContext.sql(
                "delete from s_billing.invoice_item where invoice_id in (select id from s_billing.invoice where tenant_id = '" + A
                        + "' and start_period = '2026-08-01 00:00:00')",
                "delete from s_billing.invoice where tenant_id = '" + A + "' and start_period = '2026-08-01 00:00:00'",
                "insert into s_billing.price(id, product_type, product_reference, amount, currency, created, metadata) values "
                        + "('l01-price-instance', 'INSTANCE', 'l01-m5.large', 120.00, 'EUR', now(), null), "
                        + "('l01-price-egress', 'EGRESS', 'l01-internet', 0.12, 'EUR', now(), null)",
                "insert into s_billing.usage(id, tenant_id, product_type, product_reference, quantity, created, dimensions) values "
                        + "('l01-usage-1', '" + A + "', 'INSTANCE', 'l01-m5.large', 43200, '2026-08-12 10:00:00', '{}'), "
                        + "('l01-usage-2', '" + A + "', 'EGRESS', 'l01-internet', 10, '2026-08-20 18:30:00', '{}'), "
                        // outside the period: must not be invoiced
                        + "('l01-usage-3', '" + A + "', 'EGRESS', 'l01-internet', 999, '2026-09-01 00:00:01', '{}')",
                "insert into s_billing.subscription(id, tenant_id, status, company, contact, created, updated, metadata) values "
                        + "('l01-sub-a', '" + A + "', null, '{\"name\":\"Energie Demo SA\",\"city\":\"Lyon\"}', "
                        + "'{\"first_name\":\"Alice\",\"email\":\"alice@graal.test\"}', now(), now(), null)");
    }

    @AfterEach
    void cleanUp() {
        List<String> statements = new ArrayList<>();
        for (String id : this.transactions) {
            statements.add("delete from s_billing.transaction where id = '" + id + "'");
        }
        for (String id : this.invoices) {
            statements.add("delete from s_billing.invoice_item where invoice_id = '" + id + "'");
            statements.add("delete from s_billing.invoice where id = '" + id + "'");
        }
        for (String id : this.paymentMethods) {
            statements.add("delete from s_billing.payment_method where id = '" + id + "'");
        }
        for (String reference : this.mandates) {
            statements.add("delete from s_billing.sepa_mandate where reference = '" + reference + "'");
        }
        statements.add("delete from s_billing.usage where id like 'l01-%'");
        statements.add("delete from s_billing.price where id like 'l01-%'");
        statements.add("delete from s_billing.subscription where id like 'l01-%'");
        FullContext.sql(statements.toArray(String[]::new));
        this.transactions.clear();
        this.invoices.clear();
        this.paymentMethods.clear();
        this.mandates.clear();
    }

    private EntityExchangeResult<byte[]> call(HttpMethod method, String uri, String token, String tenant, MediaType accept,
                                              MediaType contentType, String body) {
        var spec = this.client.method(method).uri(uri).accept(accept)
                .header("X-Tenant", tenant)
                .header("X-Real-IP", "203.0.113.7")
                .header("User-Agent", "graal-test/1.0");
        if (token != null) {
            spec = spec.header("Authorization", "Bearer " + token);
        }
        return (body == null ? spec : spec.contentType(contentType).bodyValue(body))
                .exchange().expectBody(byte[].class).returnResult();
    }

    private static JsonNode json(EntityExchangeResult<byte[]> result) {
        return JSON.readTree(result.getResponseBody() == null ? new byte[]{'{', '}'} : result.getResponseBody());
    }

    private static String body(EntityExchangeResult<byte[]> result) {
        return result.getResponseBody() == null ? "" : new String(result.getResponseBody(), java.nio.charset.StandardCharsets.UTF_8);
    }

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private static String carole() {
        return FullContext.userToken(FullContext.REALM_A, "sub-c");
    }

    private String setup(String token, String tenant) {
        EntityExchangeResult<byte[]> setup = call(HttpMethod.POST, "/api/v1/stripe/create-setup-intent", token, tenant,
                MediaType.APPLICATION_JSON, null, null);
        assertThat(setup.getStatus().value()).as(body(setup)).isEqualTo(200);
        String reference = json(setup).get("mandate_reference").asString();
        this.mandates.add(reference);
        return reference;
    }

    private EntityExchangeResult<byte[]> declareSepa(String token, String tenant, String reference) {
        String body = "{\"details\":{\"type\":\"sepa\",\"iban\":\"" + IBAN + "\",\"holder_name\":\"Alice Martin\"},"
                + "\"remote_payment_method_id\":\"" + reference + "\"}";
        EntityExchangeResult<byte[]> result = call(HttpMethod.POST, "/api/v1/paymentmethods", token, tenant, PAYMENT_METHOD, PAYMENT_METHOD, body);
        if (result.getStatus().value() == 201) {
            this.paymentMethods.add(json(result).get("id").asString());
        }
        return result;
    }

    @Test
    @DisplayName("manual provider: configuration, signed and sealed SEPA mandate, refusal without the permission, single-use reference")
    void aSepaMandateIsDeclaredSignedAndSealed() {
        EntityExchangeResult<byte[]> configuration = call(HttpMethod.GET, "/api/v1/stripe/public-key", carole(), A,
                MediaType.APPLICATION_JSON, null, null);
        assertThat(configuration.getStatus().value()).as(body(configuration)).isEqualTo(200);
        assertThat(json(configuration).get("provider").asString()).isEqualTo("manual");
        assertThat(body(configuration)).doesNotContain("public_key");

        assertThat(call(HttpMethod.POST, "/api/v1/stripe/create-setup-intent", carole(), A, MediaType.APPLICATION_JSON, null, null)
                .getStatus().value()).as("without an assignment").isEqualTo(403);
        assertThat(call(HttpMethod.POST, "/api/v1/stripe/create-setup-intent", null, A, MediaType.APPLICATION_JSON, null, null)
                .getStatus().value()).as("anonymous").isEqualTo(401);

        String reference = setup(alice(), A);
        assertThat(reference).startsWith("GRAAL-");
        assertThat(FullContext.queryString("select status from s_billing.sepa_mandate where reference = '" + reference + "'")).isEqualTo("pending");

        assertThat(declareSepa(carole(), A, reference).getStatus().value()).as("declare without the permission").isEqualTo(403);
        EntityExchangeResult<byte[]> created = declareSepa(alice(), A, reference);
        assertThat(created.getStatus().value()).as(body(created)).isEqualTo(201);
        JsonNode details = json(created).get("details");
        assertThat(details.get("type").asString()).isEqualTo("sepa");
        assertThat(details.get("iban").asString()).isEqualTo("FR76*******************0189");
        assertThat(details.get("mandate_reference").asString()).isEqualTo(reference);
        assertThat(details.get("holder_name").asString()).isEqualTo("Alice Martin");
        assertThat(json(created).get("status").asString()).isEqualTo("succeeded");
        assertThat(body(created)).doesNotContain(IBAN);

        assertThat(FullContext.queryString("select status from s_billing.sepa_mandate where reference = '" + reference + "'")).isEqualTo("active");
        assertThat(FullContext.queryString("select iban from s_billing.sepa_mandate where reference = '" + reference + "'"))
                .as("sealed IBAN (ADR 0015)").startsWith("enc:v2:").doesNotContain(IBAN);
        assertThat(FullContext.queryString("select signed_ip || ' ' || signed_user_agent from s_billing.sepa_mandate where reference = '" + reference + "'"))
                .isEqualTo("203.0.113.7 graal-test/1.0");
        String pmId = json(created).get("id").asString();
        assertThat(FullContext.queryString("select details from s_billing.payment_method where id = '" + pmId + "'"))
                .as("only the masked IBAN is in the database on the payment method side").doesNotContain(IBAN).contains("0189");

        EntityExchangeResult<byte[]> again = declareSepa(alice(), A, reference);
        assertThat(again.getStatus().value()).as("a reference can only be signed once").isEqualTo(400);
        assertThat(body(again)).contains("MANDATE_INVALID");

        String other = setup(alice(), A);
        EntityExchangeResult<byte[]> foreign = declareSepa(FullContext.userToken(FullContext.REALM_B, "sub-b"), B, other);
        assertThat(foreign.getStatus().value()).as("the reference of another tenant").isEqualTo(400);
        assertThat(FullContext.queryString("select status from s_billing.sepa_mandate where reference = '" + other + "'")).isEqualTo("pending");

        String card = "{\"details\":{\"type\":\"credit_card\"},\"remote_payment_method_id\":\"pm_x\"}";
        EntityExchangeResult<byte[]> refused = call(HttpMethod.POST, "/api/v1/paymentmethods", alice(), A, PAYMENT_METHOD, PAYMENT_METHOD, card);
        assertThat(refused.getStatus().value()).as("card without Stripe").isEqualTo(400);
        assertThat(body(refused)).contains("PAYMENT_PROVIDER_UNSUPPORTED");
    }

    @Test
    @DisplayName("invoice of the month → PDF read back → pending bank transfer payment → settled by the platform → invoice paid")
    void anInvoiceIsIssuedPaidByTransferAndSettled() throws Exception {
        String admin = FullContext.platformAdminToken();
        assertThat(call(HttpMethod.POST, "/api/v1/invoices?month=2026-08", alice(), A, INVOICE, null, null).getStatus().value())
                .as("the Tenant Administrator does not issue invoices").isEqualTo(403);
        assertThat(call(HttpMethod.POST, "/api/v1/invoices?month=août", admin, A, INVOICE, null, null).getStatus().value())
                .as("unreadable month").isEqualTo(400);

        EntityExchangeResult<byte[]> issued = call(HttpMethod.POST, "/api/v1/invoices?month=2026-08", admin, A, INVOICE, null, null);
        assertThat(issued.getStatus().value()).as(body(issued)).isEqualTo(201);
        JsonNode invoice = json(issued);
        String number = invoice.get("id").asString();
        this.invoices.add(number);
        assertThat(number).as("D7: GS-<year>-<rank>").matches(graal.systems.billing.InvoiceNumber.FORMAT.pattern());
        assertThat(invoice.get("status").asString()).isEqualTo("UNPAID");
        assertThat(new java.math.BigDecimal(invoice.get("total").get("amount").asString())).isEqualByComparingTo("145.44");
        assertThat(FullContext.queryString("select count(*)::text from s_billing.invoice_item where invoice_id = '" + number + "'")).isEqualTo("2");

        EntityExchangeResult<byte[]> twice = call(HttpMethod.POST, "/api/v1/invoices?month=2026-08", admin, A, INVOICE, null, null);
        assertThat(twice.getStatus().value()).isEqualTo(400);
        assertThat(body(twice)).contains("INVOICE_ALREADY_EXISTS");

        assertThat(call(HttpMethod.GET, "/api/v1/invoices/" + number + "?download", carole(), A, MediaType.ALL, null, null)
                .getStatus().value()).as("download without the permission").isEqualTo(403);
        EntityExchangeResult<byte[]> pdf = call(HttpMethod.GET, "/api/v1/invoices/" + number + "?download", alice(), A, MediaType.ALL, null, null);
        assertThat(pdf.getStatus().value()).isEqualTo(200);
        assertThat(pdf.getResponseHeaders().getContentType().toString()).isEqualTo("application/pdf");
        assertThat(pdf.getResponseHeaders().getFirst("Content-Disposition")).contains("invoice-" + number + ".pdf");
        String text;
        try (PDDocument document = Loader.loadPDF(pdf.getResponseBody())) {
            text = new PDFTextStripper().getText(document);
        }
        assertThat(text).contains("N° " + number).contains("145,44 EUR").contains("121,20 EUR")
                .contains("Période : du 01/08/2026 au 31/08/2026").contains("Energie Demo SA")
                .doesNotContain("999 Go");

        // Pay by bank transfer: an "in_person" method, the transaction waits for the referenced transfer.
        EntityExchangeResult<byte[]> transfer = call(HttpMethod.POST, "/api/v1/paymentmethods", alice(), A, PAYMENT_METHOD, PAYMENT_METHOD,
                "{\"details\":{\"type\":\"in_person\"}}");
        assertThat(transfer.getStatus().value()).as(body(transfer)).isEqualTo(201);
        String pm = json(transfer).get("id").asString();
        this.paymentMethods.add(pm);

        String pay = "/api/v1/transactions?invoiceId=" + number + "&paymentMethodId=" + pm;
        assertThat(call(HttpMethod.POST, pay, carole(), A, TRANSACTION, null, null).getStatus().value())
                .as("present the payment without the permission").isEqualTo(403);
        EntityExchangeResult<byte[]> paid = call(HttpMethod.POST, pay, alice(), A, TRANSACTION, null, null);
        assertThat(paid.getStatus().value()).as(body(paid)).isEqualTo(201);
        JsonNode transaction = json(paid);
        String tx = transaction.get("id").asString();
        this.transactions.add(tx);
        assertThat(transaction.get("status").asString()).isEqualTo("pending");
        assertThat(transaction.get("payment_reference").asString()).isEqualTo(number);
        assertThat(transaction.get("payment_method_id").asString()).isEqualTo(pm);
        assertThat(FullContext.queryString("select payment_method_id from s_billing.transaction where id = '" + tx + "'")).isEqualTo(pm);

        String settle = "[{\"op\":\"replace\",\"path\":\"/status\",\"value\":\"succeeded\"}]";
        assertThat(call(HttpMethod.PATCH, "/api/v1/transactions/" + tx, alice(), A, TRANSACTION, PATCH, settle).getStatus().value())
                .as("the Tenant Administrator does not settle their own payment").isEqualTo(403);
        assertThat(call(HttpMethod.PATCH, "/api/v1/transactions/" + tx, admin, A, TRANSACTION, PATCH,
                "[{\"op\":\"replace\",\"path\":\"/total\",\"value\":1}]").getStatus().value()).as("something other than the status").isEqualTo(400);
        EntityExchangeResult<byte[]> settled = call(HttpMethod.PATCH, "/api/v1/transactions/" + tx, admin, A, TRANSACTION, PATCH, settle);
        assertThat(settled.getStatus().value()).as(body(settled)).isEqualTo(200);
        assertThat(json(settled).get("status").asString()).isEqualTo("succeeded");
        assertThat(FullContext.queryString("select status from s_billing.invoice where id = '" + number + "'")).isEqualTo("PAID");

        EntityExchangeResult<byte[]> again = call(HttpMethod.PATCH, "/api/v1/transactions/" + tx, admin, A, TRANSACTION, PATCH, settle);
        assertThat(again.getStatus().value()).isEqualTo(400);
        assertThat(body(again)).contains("TRANSACTION_NOT_SETTLEABLE");
        assertThat(call(HttpMethod.PATCH, "/api/v1/transactions/l01-unknown", admin, A, TRANSACTION, PATCH, settle).getStatus().value())
                .isEqualTo(404);
        assertThat(call(HttpMethod.POST, pay, alice(), A, TRANSACTION, null, null).getStatus().value())
                .as("a paid invoice can no longer be paid").isEqualTo(400);

        EntityExchangeResult<byte[]> list = call(HttpMethod.GET, "/api/v1/transactions", alice(), A, TRANSACTION, null, null);
        assertThat(list.getStatus().value()).isEqualTo(200);
        assertThat(body(list)).contains(tx);
        assertThat(call(HttpMethod.GET, "/api/v1/transactions/" + tx, FullContext.userToken(FullContext.REALM_B, "sub-b"), B, TRANSACTION, null, null)
                .getStatus().value()).as("A's transaction, read by B").isEqualTo(404);
    }

    @Test
    @DisplayName("POST /stripe/webhook without Stripe configured: 501 feature_disabled billing.stripe, without a token")
    void theStripeWebhookIsDisabledWithoutStripe() {
        EntityExchangeResult<byte[]> webhook = this.client.post().uri("/api/v1/stripe/webhook")
                .header("Stripe-Signature", "t=1,v1=00").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"type\":\"payment_intent.succeeded\"}")
                .exchange().expectBody(byte[].class).returnResult();
        assertThat(webhook.getStatus().value()).isEqualTo(501);
        assertThat(body(webhook)).contains("feature_disabled").contains("billing.stripe");
    }
}
