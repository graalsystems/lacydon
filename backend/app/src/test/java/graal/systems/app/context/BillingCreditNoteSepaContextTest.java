package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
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

import javax.xml.XMLConstants;
import javax.xml.transform.stream.StreamSource;
import javax.xml.validation.SchemaFactory;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave 2 of lot L01 (2026-10-11, ADR 0038) end to end, real context and real database:
 * declared SEPA mandate → invoice (SIGNED PDF/A-3 Factur-X, key generated and sealed in the database) → direct
 * debit payment → {@code pain.008.001.08} file (validated against the ISO 20022 XSD, debtor IBAN unsealed)
 * → settlement → cancellation by a CREDIT NOTE numbered in the same sequence; and the refusals (without
 * permission, Tenant Administrator, deletion of an issued invoice).
 */
class BillingCreditNoteSepaContextTest extends FullContextTest {

    static final MediaType PAYMENT_METHOD = MediaType.parseMediaType("application/vnd.graal.systems.v1.paymentmethod+json");
    static final MediaType INVOICE = MediaType.parseMediaType("application/vnd.graal.systems.v1.invoice+json");
    static final MediaType TRANSACTION = MediaType.parseMediaType("application/vnd.graal.systems.v1.transaction+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json;charset=UTF-8");
    static final String A = FullContext.TENANT_A;
    static final String DEBTOR_IBAN = "DE89370400440532013000";
    static final ObjectMapper JSON = JsonMapper.builder().build();

    private final List<String> invoices = new ArrayList<>();
    private final List<String> transactions = new ArrayList<>();
    private final List<String> paymentMethods = new ArrayList<>();
    private final List<String> mandates = new ArrayList<>();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        cleanUp();
        FullContext.sql(
                "delete from s_billing.invoice_item where invoice_id in (select id from s_billing.invoice where tenant_id = '" + A
                        + "' and start_period = '2026-07-01 00:00:00')",
                "delete from s_billing.invoice where tenant_id = '" + A + "' and start_period = '2026-07-01 00:00:00'",
                // the direct debits due from other tests must not go into this file
                "update s_billing.transaction set status = 'cancelled' where status = 'pending' and provider = 'manual'",
                "insert into s_billing.price(id, product_type, product_reference, amount, currency, created, metadata) values "
                        + "('l01b-price', 'EGRESS', 'l01b-internet', 0.50, 'EUR', now(), null)",
                "insert into s_billing.usage(id, tenant_id, product_type, product_reference, quantity, created, dimensions) values "
                        + "('l01b-usage', '" + A + "', 'EGRESS', 'l01b-internet', 100, '2026-07-15 10:00:00', '{}')",
                "insert into s_billing.subscription(id, tenant_id, status, company, contact, created, updated, metadata) values "
                        + "('l01b-sub', '" + A + "', null, '{\"name\":\"Energie Demo SA\",\"country_code\":\"FR\"}', "
                        + "'{\"first_name\":\"Alice\",\"email\":\"alice@graal.test\"}', now(), now(), null)");
    }

    @AfterEach
    void cleanUp() {
        List<String> statements = new ArrayList<>();
        this.transactions.forEach(id -> statements.add("delete from s_billing.transaction where id = '" + id + "'"));
        this.invoices.forEach(id -> {
            statements.add("delete from s_billing.invoice_item where invoice_id = '" + id + "'");
            statements.add("delete from s_billing.invoice where id = '" + id + "'");
        });
        this.paymentMethods.forEach(id -> statements.add("delete from s_billing.payment_method where id = '" + id + "'"));
        this.mandates.forEach(ref -> statements.add("delete from s_billing.sepa_mandate where reference = '" + ref + "'"));
        statements.add("delete from s_billing.usage where id like 'l01b-%'");
        statements.add("delete from s_billing.price where id like 'l01b-%'");
        statements.add("delete from s_billing.subscription where id like 'l01b-%'");
        FullContext.sql(statements.toArray(String[]::new));
        this.transactions.clear();
        this.invoices.clear();
        this.paymentMethods.clear();
        this.mandates.clear();
    }

    private EntityExchangeResult<byte[]> call(HttpMethod method, String uri, String token, MediaType accept, MediaType type, String body) {
        var spec = this.client.method(method).uri(uri).accept(accept).header("X-Tenant", A).header("Authorization", "Bearer " + token);
        return (body == null ? spec : spec.contentType(type).bodyValue(body)).exchange().expectBody(byte[].class).returnResult();
    }

    private static JsonNode json(EntityExchangeResult<byte[]> result) {
        return JSON.readTree(result.getResponseBody());
    }

    private static String body(EntityExchangeResult<byte[]> result) {
        return result.getResponseBody() == null ? "" : new String(result.getResponseBody(), StandardCharsets.UTF_8);
    }

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private static String carole() {
        return FullContext.userToken(FullContext.REALM_A, "sub-c");
    }

    @Test
    @DisplayName("mandate → signed Factur-X invoice → direct debit → valid pain.008 file → settlement → numbered credit note")
    void sepaCollectionThenCreditNote() throws Exception {
        String admin = FullContext.platformAdminToken();
        // The SEPA mandate, declared by the Tenant Administrator
        EntityExchangeResult<byte[]> setup = call(HttpMethod.POST, "/api/v1/stripe/create-setup-intent", alice(), MediaType.APPLICATION_JSON, null, null);
        String reference = json(setup).get("mandate_reference").asString();
        this.mandates.add(reference);
        EntityExchangeResult<byte[]> pm = call(HttpMethod.POST, "/api/v1/paymentmethods", alice(), PAYMENT_METHOD, PAYMENT_METHOD,
                "{\"details\":{\"type\":\"sepa\",\"iban\":\"" + DEBTOR_IBAN + "\",\"holder_name\":\"Énergie Démo SA\"},\"remote_payment_method_id\":\"" + reference + "\"}");
        assertThat(pm.getStatus().value()).as(body(pm)).isEqualTo(201);
        String paymentMethod = json(pm).get("id").asString();
        this.paymentMethods.add(paymentMethod);

        // The July invoice: signed PDF/A-3, key generated then SEALED in the database
        EntityExchangeResult<byte[]> issued = call(HttpMethod.POST, "/api/v1/invoices?month=2026-07", admin, INVOICE, null, null);
        assertThat(issued.getStatus().value()).as(body(issued)).isEqualTo(201);
        String number = json(issued).get("id").asString();
        this.invoices.add(number);
        assertThat(json(issued).get("kind").asString()).isEqualTo("invoice");
        byte[] pdf = call(HttpMethod.GET, "/api/v1/invoices/" + number + "?download", alice(), MediaType.ALL, null, null).getResponseBody();
        try (PDDocument document = Loader.loadPDF(pdf)) {
            assertThat(document.getSignatureDictionaries()).as("PAdES signed").hasSize(1);
            assertThat(document.getSignatureDictionaries().get(0).getSubFilter()).isEqualTo("ETSI.CAdES.detached");
            assertThat(document.getDocumentCatalog().getNames().getEmbeddedFiles().getNames()).containsKey("factur-x.xml");
            assertThat(document.getDocumentCatalog().getMetadata()).isNotNull();
        }
        String sealedKey = FullContext.queryString("select private_key from s_billing.signing_key where id = 'default'");
        assertThat(sealedKey).as("sealed signing key (ADR 0015)").startsWith("enc:v2:");
        Tenant namesake = new Tenant();
        namesake.setId("graal-billing-signing");
        assertThatThrownBy(() -> this.context.getBean(TenantSecretStore.class).open(namesake, "signing-key:default", sealedKey))
                .as("no organization opens it").isInstanceOf(IllegalStateException.class);

        // The payment by direct debit waits for the SEPA file
        String pay = "/api/v1/transactions?invoiceId=" + number + "&paymentMethodId=" + paymentMethod;
        EntityExchangeResult<byte[]> paid = call(HttpMethod.POST, pay, alice(), TRANSACTION, null, null);
        assertThat(paid.getStatus().value()).as(body(paid)).isEqualTo(201);
        String tx = json(paid).get("id").asString();
        this.transactions.add(tx);
        assertThat(json(paid).get("status").asString()).isEqualTo("pending");

        // The pain.008 file: platform only
        assertThat(call(HttpMethod.POST, "/api/v1/sepa/direct-debits", carole(), MediaType.ALL, null, null).getStatus().value()).isEqualTo(403);
        assertThat(call(HttpMethod.POST, "/api/v1/sepa/direct-debits", alice(), MediaType.ALL, null, null).getStatus().value())
                .as("the Tenant Administrator does not produce the operator's file").isEqualTo(403);
        assertThat(call(HttpMethod.POST, "/api/v1/sepa/direct-debits?collection_date=hier", admin, MediaType.ALL, null, null).getStatus().value()).isEqualTo(400);
        EntityExchangeResult<byte[]> file = call(HttpMethod.POST, "/api/v1/sepa/direct-debits?collection_date=2099-01-15", admin, MediaType.ALL, null, null);
        assertThat(file.getStatus().value()).as(body(file)).isEqualTo(200);
        assertThat(file.getResponseHeaders().getContentType().toString()).startsWith("application/xml");
        assertThat(file.getResponseHeaders().getFirst("X-Sepa-Transactions")).isEqualTo("1");
        SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI)
                .newSchema(new StreamSource(getClass().getResourceAsStream("/sepa/pain.008.001.08.xsd")))
                .newValidator().validate(new StreamSource(new ByteArrayInputStream(file.getResponseBody())));
        String xml = body(file);
        assertThat(xml).contains("<IBAN>" + DEBTOR_IBAN + "</IBAN>").contains("<MndtId>" + reference + "</MndtId>")
                .contains("<SeqTp>FRST</SeqTp>").contains("<ReqdColltnDt>2099-01-15</ReqdColltnDt>").contains("Facture " + number)
                .contains("<Id>FR12ZZZ123456</Id>").contains("<Nm>Energie Demo SA</Nm>");
        assertThat(FullContext.queryString("select status from s_billing.transaction where id = '" + tx + "'")).isEqualTo("commited");
        assertThat(FullContext.queryString("select (first_collection_at is not null)::text from s_billing.sepa_mandate where reference = '" + reference + "'"))
                .isEqualTo("true");
        assertThat(call(HttpMethod.POST, "/api/v1/sepa/direct-debits", admin, MediaType.ALL, null, null).getStatus().value())
                .as("already presented: nothing left to debit").isEqualTo(204);

        // The bank statement read: the platform settles the presented direct debit
        EntityExchangeResult<byte[]> settled = call(HttpMethod.PATCH, "/api/v1/transactions/" + tx, admin, TRANSACTION, PATCH,
                "[{\"op\":\"replace\",\"path\":\"/status\",\"value\":\"succeeded\"}]");
        assertThat(settled.getStatus().value()).as(body(settled)).isEqualTo(200);
        assertThat(FullContext.queryString("select status from s_billing.invoice where id = '" + number + "'")).isEqualTo("PAID");

        // An issued invoice is not deleted; it is canceled by a credit note
        assertThat(call(HttpMethod.DELETE, "/api/v1/invoices/" + number, admin, INVOICE, null, null).getStatus().value()).isEqualTo(400);
        String cancel = "/api/v1/invoices/" + number + "/credit-notes";
        assertThat(call(HttpMethod.POST, cancel, carole(), INVOICE, null, null).getStatus().value()).isEqualTo(403);
        assertThat(call(HttpMethod.POST, cancel, alice(), INVOICE, null, null).getStatus().value()).isEqualTo(403);
        assertThat(call(HttpMethod.POST, "/api/v1/invoices/l01b-unknown/credit-notes", admin, INVOICE, null, null).getStatus().value()).isEqualTo(404);
        EntityExchangeResult<byte[]> credit = call(HttpMethod.POST, cancel, admin, INVOICE, null, null);
        assertThat(credit.getStatus().value()).as(body(credit)).isEqualTo(201);
        JsonNode note = json(credit);
        String creditNumber = note.get("id").asString();
        this.invoices.add(creditNumber);
        assertThat(note.get("kind").asString()).isEqualTo("credit_note");
        assertThat(note.get("credited_invoice_id").asString()).isEqualTo(number);
        assertThat(note.get("status").asString()).as("paid invoice: credit note to be refunded").isEqualTo("REFUND_DUE");
        // D7 (ADR 0098): credit note and invoice in the SAME annual sequence GS-<year>-<rank>, next rank.
        java.util.regex.Matcher invoiceRank = graal.systems.billing.InvoiceNumber.FORMAT.matcher(number);
        java.util.regex.Matcher creditRank = graal.systems.billing.InvoiceNumber.FORMAT.matcher(creditNumber);
        assertThat(invoiceRank.matches() && creditRank.matches()).as(number + " then " + creditNumber).isTrue();
        assertThat(creditRank.group(1)).as("same year").isEqualTo(invoiceRank.group(1));
        assertThat(Long.parseLong(creditRank.group(2))).as("same sequence, next number").isEqualTo(Long.parseLong(invoiceRank.group(2)) + 1);
        assertThat(new java.math.BigDecimal(note.get("total").get("amount").asString())).isNegative();
        assertThat(FullContext.queryString("select status || ' ' || credit_note_id from s_billing.invoice where id = '" + number + "'"))
                .isEqualTo("CANCELLED " + creditNumber);
        assertThat(call(HttpMethod.POST, cancel, admin, INVOICE, null, null).getStatus().value()).as("already cancelled").isEqualTo(400);
        byte[] creditPdf = call(HttpMethod.GET, "/api/v1/invoices/" + creditNumber + "?download", alice(), MediaType.ALL, null, null).getResponseBody();
        try (PDDocument document = Loader.loadPDF(creditPdf)) {
            String text = new org.apache.pdfbox.text.PDFTextStripper().getText(document);
            assertThat(text).contains("AVOIR").contains("Annule la facture " + number);
            String fx = new String(document.getDocumentCatalog().getNames().getEmbeddedFiles().getNames().get("factur-x.xml")
                    .getEmbeddedFile().toByteArray(), StandardCharsets.UTF_8);
            assertThat(fx).contains("<ram:TypeCode>381</ram:TypeCode>").contains("<ram:IssuerAssignedID>" + number + "</ram:IssuerAssignedID>");
        }
        EntityExchangeResult<byte[]> list = call(HttpMethod.GET, "/api/v1/invoices", alice(), INVOICE, null, null);
        assertThat(body(list)).contains(creditNumber).contains("credit_note");
        // The canceled month is issued again (a corrected invoice), without a gap in the numbering.
        EntityExchangeResult<byte[]> reissued = call(HttpMethod.POST, "/api/v1/invoices?month=2026-07", admin, INVOICE, null, null);
        assertThat(reissued.getStatus().value()).as("the cancelled month is issued again: " + body(reissued)).isEqualTo(201);
        this.invoices.add(json(reissued).get("id").asString());
    }
}
