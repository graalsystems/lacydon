package graal.systems.billing.jdbc;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.Constants;
import graal.systems.billing.Invoice;
import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import javax.money.Monetary;
import javax.money.MonetaryAmount;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Only one non-cancelled invoice per tenant and per month, in the DATABASE (changelog
 * {@code billing-updates-0.5-facture-unique-par-mois}, ADR 0089): two concurrent issues that both passed
 * the {@code InvoiceManager} check — two leader replicas during the election window, or the automatic
 * issue and a {@code POST /invoices} — leave only one invoice; the second returns
 * {@code INVOICE_ALREADY_EXISTS}. A credit note of the same period, and an invoice reissued after cancellation,
 * pass.
 */
class InvoicePeriodUniquenessOnPostgresTest {

    static final Instant SEPTEMBER = Instant.parse("2026-09-01T00:00:00Z");
    static final AtomicInteger NUMBERS = new AtomicInteger(100);

    static ReplicaTestDatabase db;
    static R2DbcInvoiceRepositoryAdapterImpl invoices;

    @BeforeAll
    static void base() throws Exception {
        db = ReplicaTestDatabase.create("invoice_period_unique");
        db.migrate("s_billing", "classpath:/db/changelog/db.changelog-billing-master.xml");
        invoices = new R2DbcInvoiceRepositoryAdapterImpl(db.newDatabaseClient(), JsonMapper.builder().build());
    }

    static Tenant tenant(String id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        return tenant;
    }

    static MonetaryAmount eur(String amount) {
        return Monetary.getDefaultAmountFactory().setCurrency("EUR").setNumber(new BigDecimal(amount))
                .setContext(Constants.DEFAULT_MONETARY_CONTEXT).create();
    }

    static Invoice invoice(String kind) {
        Invoice invoice = new Invoice();
        invoice.setId("GS" + NUMBERS.incrementAndGet());
        invoice.setKind(kind);
        invoice.setStatus(Invoice.CREDIT_NOTE.equals(kind) ? "ISSUED" : "UNPAID");
        invoice.setTotal(eur("12.00"));
        invoice.setSubTotal(eur("10.00"));
        invoice.setTaxesTotal(eur("2.00"));
        invoice.setStartPeriod(SEPTEMBER);
        invoice.setEndPeriod(Instant.parse("2026-09-30T23:59:59.999Z"));
        invoice.setCreated(Instant.parse("2026-10-01T02:00:00Z"));
        invoice.setUpdated(invoice.getCreated());
        invoice.setDaysUntilDue(Instant.parse("2026-10-31T02:00:00Z"));
        return invoice;
    }

    @Test
    @DisplayName("two invoices for the same month, written at the same time: only one passes, the other returns INVOICE_ALREADY_EXISTS")
    void concurrentIssuesLeaveOneInvoice() {
        Tenant tenant = tenant("unique-concurrent");
        List<Object> outcomes = Mono.zip(
                        invoices.createInvoice(tenant, invoice(Invoice.INVOICE)).<Object>map(Invoice::getId).onErrorResume(e -> Mono.just(e)),
                        invoices.createInvoice(tenant, invoice(Invoice.INVOICE)).<Object>map(Invoice::getId).onErrorResume(e -> Mono.just(e)))
                .map(t -> List.of(t.getT1(), t.getT2()))
                .block();
        assertThat(outcomes).filteredOn(o -> o instanceof String).hasSize(1);
        assertThat(outcomes).filteredOn(o -> o instanceof InternalException).hasSize(1)
                .allSatisfy(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("INVOICE_ALREADY_EXISTS"));
        assertThat(invoices.anyInvoiceForPeriod(tenant, SEPTEMBER).block()).isTrue();
        assertThat(invoices.anyInvoiceForPeriod(tenant, Instant.parse("2026-08-01T00:00:00Z")).block()).isFalse();
        assertThat(invoices.anyInvoiceForPeriod(tenant("another"), SEPTEMBER).block()).as("another tenant").isFalse();
    }

    @Test
    @DisplayName("a credit note for the same period passes; once cancelled, the invoice lets the month be reissued — and the month stays “already invoiced”")
    void creditNotesAndReissuesAreAllowed() throws Exception {
        Tenant tenant = tenant("unique-reissue");
        Invoice first = invoices.createInvoice(tenant, invoice(Invoice.INVOICE)).block();
        Invoice credit = invoice(Invoice.CREDIT_NOTE);
        credit.setCreditedInvoiceId(first.getId());
        invoices.createInvoice(tenant, credit).block();
        assertThatThrownBy(() -> invoices.createInvoice(tenant, invoice(Invoice.INVOICE)).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("INVOICE_ALREADY_EXISTS");

        db.execute("update s_billing.invoice set status = 'CANCELLED' where id = '" + first.getId() + "'");
        assertThat(invoices.findInvoiceForPeriod(tenant, SEPTEMBER).blockOptional()).as("no more non-cancelled invoice").isEmpty();
        assertThat(invoices.anyInvoiceForPeriod(tenant, SEPTEMBER).block())
                .as("automatic issuance does not reissue a cancelled month").isTrue();
        assertThat(invoices.createInvoice(tenant, invoice(Invoice.INVOICE)).block()).as("explicit reissue").isNotNull();
    }
}
