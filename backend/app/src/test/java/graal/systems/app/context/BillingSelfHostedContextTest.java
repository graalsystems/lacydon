package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.GraalApplication;
import graal.systems.app.Guard;
import graal.systems.billing.BillingMode;
import graal.systems.billing.api.EditorBillingOperations;
import graal.systems.billing.domain.MonthlyInvoiceIssuer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The {@code self-hosted} mode, the application's DEFAULT (ADR 0089), on the REAL context: real database, real security
 * chain, real routers.
 *
 * <ul>
 *   <li>each operation of {@link EditorBillingOperations#CUT} answers <strong>501 {@code feature_disabled}</strong>
 *       {@value EditorBillingOperations#FEATURE} to the PLATFORM administrator — the caller who, in {@code saas},
 *       issues, settles and cancels — without writing anything. The reason proves that it is the billing router (and not
 *       the contract fallback, which would name the {@code operationId}) that answered: the route exists, the mode turns
 *       it off;</li>
 *   <li>internal chargeback remains served: costs, usages, prices (read and write), estimates, invoices
 *       read-only (empty), subscriptions;</li>
 *   <li>the monthly issuer does not run; an anonymous caller still gets 401 on a protected route.</li>
 * </ul>
 *
 * <p>The {@code saas} mode is that of the shared context ({@link FullContext}): the existing billing tests
 * ({@code BillingPaymentFlowContextTest}, {@code BillingCreditNoteSepaContextTest}, {@code BillingWritesContextTest})
 * are its "saas unchanged" proof.</p>
 */
@SpringBootTest(classes = GraalApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS)
@AutoConfigureWebTestClient(timeout = "PT30S")
@Guard
class BillingSelfHostedContextTest {

    static final MediaType INVOICE = MediaType.parseMediaType("application/vnd.graal.systems.v1.invoice+json");
    static final MediaType TRANSACTION = MediaType.parseMediaType("application/vnd.graal.systems.v1.transaction+json");
    static final MediaType PAYMENT_METHOD = MediaType.parseMediaType("application/vnd.graal.systems.v1.paymentmethod+json");
    static final MediaType PRICE = MediaType.parseMediaType("application/vnd.graal.systems.v1.price+json");
    static final MediaType USAGE = MediaType.parseMediaType("application/vnd.graal.systems.v1.usage+json");
    static final MediaType COSTS = MediaType.parseMediaType("application/vnd.graal.systems.v1.costs+json");
    static final MediaType SUBSCRIPTION = MediaType.parseMediaType("application/vnd.graal.systems.v1.subscription+json");
    static final MediaType ESTIMATION = MediaType.parseMediaType("application/vnd.graal.systems.v1.estimation+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");
    static final MediaType SUBSCRIPTION_USAGE = MediaType.parseMediaType("application/vnd.graal.systems.v1.subscription-usage+json");
    static final String A = FullContext.TENANT_A;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        FullContext.properties().forEach((name, value) -> {
            if (!name.equals(BillingMode.PROPERTY) && !name.startsWith("graal.billing.invoices.auto.")) {
                registry.add(name, () -> value);
            }
        });
        // The application default, set EXPLICITLY: the test does not depend on the application.yml line.
        registry.add(BillingMode.PROPERTY, () -> "self-hosted");
        // ADR 0089, workstream 5: the subscribed vCPUs, read through GET /subscription-usage.
        registry.add("graal.billing.subscription.vcpu", () -> "64");
    }

    @Autowired
    WebTestClient client;

    @Autowired
    ConfigurableApplicationContext context;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        cleanUp();
        FullContext.sql(
                "insert into s_billing.invoice(id, tenant_id, total, sub_total, taxes_total, currency, status, start_period, end_period, "
                        + "days_until_due, kind, created, updated) values ('sh-invoice', '" + A + "', 12.00, 10.00, 2.00, 'EUR', 'UNPAID', "
                        + "'2026-07-01 00:00:00', '2026-07-31 23:59:59.999', now(), 'invoice', now(), now())",
                "insert into s_billing.subscription(id, tenant_id, status, company, contact, created, updated, metadata) values "
                        + "('sh-sub-a', '" + A + "', null, '{\"name\":\"Energie Demo SA\"}', '{\"email\":\"alice@graal.test\"}', now(), now(), null)");
    }

    @AfterEach
    void cleanUp() {
        FullContext.sql(
                "delete from s_billing.invoice_item where tenant_id = '" + A + "' and invoice_id in "
                        + "(select id from s_billing.invoice where tenant_id = '" + A + "' and start_period >= '2026-07-01' and start_period < '2026-09-01')",
                "delete from s_billing.invoice where tenant_id = '" + A + "' and start_period >= '2026-07-01' and start_period < '2026-09-01'",
                "delete from s_billing.subscription where id like 'sh-%'",
                "delete from s_billing.price where product_reference like 'sh-%'");
    }

    private EntityExchangeResult<String> call(HttpMethod method, String uri, String token, MediaType accept, MediaType contentType, String body) {
        WebTestClient.RequestBodySpec spec = this.client.method(method).uri(uri).accept(accept).header("X-Tenant", A);
        if (token != null) {
            spec = spec.header("Authorization", "Bearer " + token);
        }
        return (body == null ? spec : spec.contentType(contentType).bodyValue(body)).exchange().expectBody(String.class).returnResult();
    }

    /** A request that REACHES the route of each disabled operation (headers and parameters required by its predicates). */
    private EntityExchangeResult<String> request(EditorBillingOperations.Operation operation, String admin) {
        return switch (operation.operationId()) {
            case "createInvoice" -> call(HttpMethod.POST, "/api/v1/invoices?month=2026-08", admin, INVOICE, null, null);
            case "updateInvoice" -> call(HttpMethod.PATCH, "/api/v1/invoices/sh-invoice", admin, INVOICE, PATCH,
                    "[{\"op\":\"replace\",\"path\":\"/status\",\"value\":\"PAID\"}]");
            case "deleteInvoiceById" -> call(HttpMethod.DELETE, "/api/v1/invoices/sh-invoice", admin, INVOICE, null, null);
            case "cancelInvoice" -> call(HttpMethod.POST, "/api/v1/invoices/sh-invoice/credit-notes", admin, INVOICE, null, null);
            case "createTransaction" -> call(HttpMethod.POST, "/api/v1/transactions?invoiceId=sh-invoice&paymentMethodId=sh-pm", admin,
                    TRANSACTION, null, null);
            case "updateTransaction" -> call(HttpMethod.PATCH, "/api/v1/transactions/sh-tx", admin, TRANSACTION, PATCH,
                    "[{\"op\":\"replace\",\"path\":\"/status\",\"value\":\"succeeded\"}]");
            case "createSepaDirectDebits" -> call(HttpMethod.POST, "/api/v1/sepa/direct-debits", admin, MediaType.APPLICATION_XML, null, null);
            case "createPaymentMethod" -> call(HttpMethod.POST, "/api/v1/paymentmethods", admin, PAYMENT_METHOD, PAYMENT_METHOD,
                    "{\"details\":{\"type\":\"in_person\"}}");
            case "updatePaymentMethod" -> call(HttpMethod.PATCH, "/api/v1/paymentmethods/sh-pm", admin, PAYMENT_METHOD, PATCH,
                    "[{\"op\":\"replace\",\"path\":\"/favorite\",\"value\":true}]");
            case "deletePaymentMethodById" -> call(HttpMethod.DELETE, "/api/v1/paymentmethods/sh-pm", admin, PAYMENT_METHOD, null, null);
            case "stripePublicKey" -> call(HttpMethod.GET, "/api/v1/stripe/public-key", admin, MediaType.APPLICATION_JSON, null, null);
            case "stripeCreateSetupIntent" -> call(HttpMethod.POST, "/api/v1/stripe/create-setup-intent", admin, MediaType.APPLICATION_JSON, null, null);
            // Public (called by Stripe): without token.
            case "stripeWebhook" -> this.client.post().uri("/api/v1/stripe/webhook").header("Stripe-Signature", "t=1,v1=00")
                    .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"type\":\"payment_intent.succeeded\"}")
                    .exchange().expectBody(String.class).returnResult();
            default -> throw new IllegalStateException("disabled operation without a test request: " + operation);
        };
    }

    @Test
    @DisplayName("self-hosted: every write of the vendor's billing → 501 feature_disabled billing.editor-invoicing, nothing written")
    void editorBillingWritesAreDisabled() {
        assertThat(this.context.getBean(BillingMode.class)).isEqualTo(BillingMode.SELF_HOSTED);
        String admin = FullContext.platformAdminToken();
        List<String> violations = new ArrayList<>();
        for (EditorBillingOperations.Operation operation : EditorBillingOperations.CUT) {
            EntityExchangeResult<String> result = request(operation, admin);
            String body = String.valueOf(result.getResponseBody());
            if (result.getStatus().value() != 501 || !body.contains("feature_disabled") || !body.contains(EditorBillingOperations.FEATURE)) {
                violations.add(operation.operationId() + " " + operation.method() + " " + operation.path() + " → "
                        + result.getStatus().value() + " " + body);
            }
        }
        assertThat(violations).as("disabled operations that do not answer 501 " + EditorBillingOperations.FEATURE).isEmpty();
        assertThat(EditorBillingOperations.CUT).as("the exhaustive list of the commit and of backend/CLAUDE.md").hasSize(13);

        assertThat(FullContext.queryString("select count(*)::text from s_billing.invoice where tenant_id = '" + A
                + "' and start_period = '2026-08-01 00:00:00'")).as("no invoice issued").isEqualTo("0");
        assertThat(FullContext.queryString("select status || ' ' || kind from s_billing.invoice where id = 'sh-invoice'"))
                .as("neither modified, nor deleted, nor cancelled by a credit note").isEqualTo("UNPAID invoice");
        assertThat(FullContext.queryString("select count(*)::text from s_billing.invoice where credited_invoice_id = 'sh-invoice'"))
                .isEqualTo("0");
    }

    @Test
    @DisplayName("self-hosted: internal chargeback is still served — costs, usage, prices (read and write), estimates, read-only invoices")
    void internalChargebackIsServed() {
        String admin = FullContext.platformAdminToken();
        String alice = FullContext.userToken(FullContext.REALM_A, "sub-a");

        assertThat(call(HttpMethod.GET, "/api/v1/costs", alice, COSTS, null, null).getStatus().value()).as("GET /costs").isEqualTo(200);
        assertThat(call(HttpMethod.GET, "/api/v1/costs/projects", alice, COSTS, null, null).getStatus().value()).as("GET /costs/projects").isEqualTo(200);
        assertThat(call(HttpMethod.GET, "/api/v1/usages", alice, USAGE, null, null).getStatus().value()).as("GET /usages").isEqualTo(200);
        assertThat(call(HttpMethod.GET, "/api/v1/prices", alice, PRICE, null, null).getStatus().value()).as("GET /prices").isEqualTo(200);
        assertThat(call(HttpMethod.GET, "/api/v1/invoices", alice, INVOICE, null, null).getStatus().value()).as("GET /invoices").isEqualTo(200);
        assertThat(call(HttpMethod.GET, "/api/v1/subscriptions", alice, SUBSCRIPTION, null, null).getStatus().value())
                .as("GET /subscriptions").isEqualTo(200);
        EntityExchangeResult<String> estimation = call(HttpMethod.POST, "/api/v1/estimations", alice, ESTIMATION, ESTIMATION,
                "{\"instance_type\":\"sh-unknown\",\"instances\":1,\"duration\":60}");
        assertThat(estimation.getStatus().value()).as("POST /estimations: not disabled (%s)", estimation.getResponseBody()).isNotIn(404, 405, 501);

        // The customer's INTERNAL price list: the platform administrator sets its prices.
        EntityExchangeResult<String> price = this.client.post().uri("/api/v1/prices").accept(PRICE).contentType(PRICE)
                .header("Authorization", "Bearer " + admin).header("X-Tenant", FullContext.ADMIN_TENANT)
                .bodyValue("{\"product_type\":\"INSTANCE\",\"product_reference\":\"sh-m5.large\",\"amount\":{\"amount\":120,\"currency\":\"EUR\"}}")
                .exchange().expectBody(String.class).returnResult();
        assertThat(price.getStatus().value()).as("POST /prices: %s", price.getResponseBody()).isEqualTo(201);
    }

    @Test
    @DisplayName("self-hosted: the monthly issuer does not run; an anonymous caller still gets 401 on a disabled write")
    void nothingRunsAndSecurityComesFirst() {
        assertThat(this.context.getBean(MonthlyInvoiceIssuer.class).isRunning()).as("monthly issuer").isFalse();
        assertThat(call(HttpMethod.POST, "/api/v1/invoices?month=2026-08", null, INVOICE, null, null).getStatus().value())
                .as("anonymous").isEqualTo(401);
    }

    @Test
    @DisplayName("self-hosted: GET /subscription-usage — subscribed, quota (unknown here, with its reason), allocated peak; platform only")
    void subscriptionUsage() throws Exception {
        FullContext.sql(
                "insert into s_system.instance_type(id, cpus, family, generation, gpus, memory, storage) values "
                        + "('sh-m', 4, 'sh', 1, 0, '8192MB', '10240MB') on conflict do nothing",
                // Two runs that overlap in two tenants: 2 × 4 vCPU + 1 × 4 vCPU = 12 vCPU at peak.
                "insert into s_billing.usage(id, tenant_id, product_type, product_reference, quantity, created, dimensions) values "
                        + "('sh-u1', '" + A + "', 'INSTANCE', 'sh-m', 240, now() - interval '1 hour', '{\"run_id\":\"sh-r1\",\"instances\":\"2\"}'), "
                        + "('sh-u2', '" + FullContext.TENANT_B + "', 'INSTANCE', 'sh-m', 60, now() - interval '90 minutes', '{\"run_id\":\"sh-r2\",\"instances\":\"1\"}')");
        try {
            EntityExchangeResult<String> ok = this.client.get().uri("/api/v1/subscription-usage").accept(SUBSCRIPTION_USAGE)
                    .header("Authorization", "Bearer " + FullContext.platformAdminToken()).header("X-Tenant", FullContext.ADMIN_TENANT)
                    .exchange().expectBody(String.class).returnResult();
            assertThat(ok.getStatus().value()).as("platform: %s", ok.getResponseBody()).isEqualTo(200);
            tools.jackson.databind.JsonNode usage = new tools.jackson.databind.ObjectMapper().readTree(ok.getResponseBody());
            assertThat(usage.path("mode").asString()).isEqualTo("self-hosted");
            assertThat(new java.math.BigDecimal(usage.path("vcpu_subscribed").asString())).isEqualByComparingTo("64");
            // The context has no Kubernetes infrastructure: quota unknown, null (never 0), and the reason.
            assertThat(usage.has("vcpu_quota")).isTrue();
            assertThat(usage.path("vcpu_quota").isNull()).isTrue();
            assertThat(usage.path("vcpu_quota_status").asString()).isEqualTo("no_infrastructure");
            assertThat(new java.math.BigDecimal(usage.path("vcpu_peak_allocated").asString()))
                    .as("at least the overlap of the two runs: %s", usage).isGreaterThanOrEqualTo(new java.math.BigDecimal("12"));
            assertThat(usage.path("period").has("from")).isTrue();
            // The monthly statement: 365 days by default, so thirteen months, the current one last and open.
            assertThat(usage.path("months").size()).as("%s", usage.path("months")).isBetween(12, 13);
            tools.jackson.databind.JsonNode current = usage.path("months").get(usage.path("months").size() - 1);
            assertThat(current.path("month").asString())
                    .isEqualTo(java.time.YearMonth.now(java.time.ZoneOffset.UTC).toString());
            assertThat(current.path("complete").asBoolean()).isFalse();
            assertThat(current.has("vcpu_peak_allocated")).isTrue();

            // A TENANT administrator has no access to it: the quota and the peak cover the whole installation.
            assertThat(call(HttpMethod.GET, "/api/v1/subscription-usage", FullContext.userToken(FullContext.REALM_A, "sub-a"),
                    SUBSCRIPTION_USAGE, null, null).getStatus().value()).as("administrator of tenant A").isEqualTo(403);
            assertThat(call(HttpMethod.GET, "/api/v1/subscription-usage", null, SUBSCRIPTION_USAGE, null, null).getStatus().value())
                    .as("anonymous").isEqualTo(401);
        } finally {
            FullContext.sql("delete from s_billing.usage where id in ('sh-u1', 'sh-u2')", "delete from s_system.instance_type where id = 'sh-m'");
        }
    }
}
