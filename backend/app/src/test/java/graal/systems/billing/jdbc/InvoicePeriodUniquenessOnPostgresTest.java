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
 * Une seule facture non annulée par locataire et par mois, dans la BASE (changelog
 * {@code billing-updates-0.5-facture-unique-par-mois}, ADR 0089) : deux émissions concurrentes qui ont toutes deux passé
 * la vérification d'{@code InvoiceManager} — deux répliques leader pendant la fenêtre de l'élection, ou l'émission
 * automatique et un {@code POST /invoices} — ne laissent qu'une facture ; la seconde rend
 * {@code INVOICE_ALREADY_EXISTS}. Un avoir de la même période, et une facture réémise après annulation, passent.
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
    @DisplayName("deux factures du même mois, écrites en même temps : une seule passe, l'autre rend INVOICE_ALREADY_EXISTS")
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
        assertThat(invoices.anyInvoiceForPeriod(tenant("un-autre"), SEPTEMBER).block()).as("un autre locataire").isFalse();
    }

    @Test
    @DisplayName("un avoir de la même période passe ; annulée, la facture laisse réémettre le mois — et le mois reste « déjà facturé »")
    void creditNotesAndReissuesAreAllowed() throws Exception {
        Tenant tenant = tenant("unique-reissue");
        Invoice first = invoices.createInvoice(tenant, invoice(Invoice.INVOICE)).block();
        Invoice credit = invoice(Invoice.CREDIT_NOTE);
        credit.setCreditedInvoiceId(first.getId());
        invoices.createInvoice(tenant, credit).block();
        assertThatThrownBy(() -> invoices.createInvoice(tenant, invoice(Invoice.INVOICE)).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("INVOICE_ALREADY_EXISTS");

        db.execute("update s_billing.invoice set status = 'CANCELLED' where id = '" + first.getId() + "'");
        assertThat(invoices.findInvoiceForPeriod(tenant, SEPTEMBER).blockOptional()).as("plus de facture non annulée").isEmpty();
        assertThat(invoices.anyInvoiceForPeriod(tenant, SEPTEMBER).block())
                .as("l'émission automatique ne réémet pas un mois annulé").isTrue();
        assertThat(invoices.createInvoice(tenant, invoice(Invoice.INVOICE)).block()).as("réémission explicite").isNotNull();
    }
}
