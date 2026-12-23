package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.Constants;
import graal.systems.billing.Invoice;
import graal.systems.billing.InvoiceItem;
import graal.systems.billing.InvoiceNumber;
import graal.systems.billing.Price;
import graal.systems.billing.StandardErrorCodes;
import graal.systems.billing.Subscription;
import graal.systems.billing.UsageForTypeAndReference;
import graal.systems.billing.adapter.IdentifierGeneratorRepositoryAdapter;
import graal.systems.billing.adapter.InvoiceRepositoryAdapter;
import graal.systems.billing.adapter.MessageSenderAdapter;
import graal.systems.billing.adapter.PriceRepositoryAdapter;
import graal.systems.billing.adapter.SubscriptionRepositoryAdapter;
import graal.systems.billing.adapter.UsageRepositoryAdapter;
import graal.systems.billing.port.InvoiceManagerInputPort;
import graal.systems.billing.port.PaymentMethodManagerInputPort;
import graal.systems.core.*;
import graal.systems.core.date.InstantFactory;
import graal.systems.core.reactive.Blocking;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.util.MimeTypeUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;

import javax.money.Monetary;
import javax.money.MonetaryAmount;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Invoices: generation, reading, PDF download, update by an administrator.
 *
 * <p><b>Generation is back (lot L01, 2026-10-10, ADR 0037)</b>, turned off with 501
 * {@code billing.invoice-generation} since the removal of iText (AGPLv3, R3.1, 2026-09-30). The PDF is
 * drawn by {@link InvoicePdfRenderer} (Apache PDFBox). {@code POST /invoices?month=YYYY-MM}, by
 * the platform administrator: the usage of the month, valued with the price grid as in
 * the old computation (instance: monthly price / minutes in a month × minutes; traffic and logs: price
 * per GB × GB), VAT at 20 %, due in {@value Constants#DAYS_UNTIL_DUE} days, number drawn from the sequence
 * {@code s_billing.identifier} ({@code GS<n>}). Number, invoice, lines and PDF are written in ONE
 * transaction: a failure does not consume a number (the sequence must remain continuous, CGI ann. II
 * art. 242 nonies A). A second invoice for the same month and tenant is refused
 * (400 {@code INVOICE_ALREADY_EXISTS}).</p>
 *
 * <p>An invoice WITHOUT a document (written before this lot, or by hand) can still be downloaded: its PDF
 * is rendered on first request, then kept. The generation 501 no longer exists.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class InvoiceManager implements InvoiceManagerInputPort {

    private final graal.systems.security.rbac.RbacService rbacService;

    /** Former name of the turned-off feature (501 until 2026-10-10), kept for the logs. */
    public static final String INVOICE_GENERATION = "billing.invoice-generation";

    private final InvoiceRepositoryAdapter invoiceRepositoryAdapter;
    private final InstantFactory instantFactory;
    private final UsageRepositoryAdapter usageRepositoryAdapter;
    private final PriceRepositoryAdapter priceRepositoryAdapter;
    private final SubscriptionRepositoryAdapter subscriptionRepositoryAdapter;
    private final PaymentMethodManagerInputPort paymentMethodManagerInputPort;
    private final IdentifierGeneratorRepositoryAdapter identifierGeneratorRepositoryAdapter;
    private final MessageSenderAdapter messageSenderAdapter;
    private final InvoicePdfRenderer invoicePdfRenderer;
    private final BillingProperties billingProperties;
    private final ReactiveTransactionManager transactionManager;
    private final graal.systems.billing.adapter.LocalTransactionRepositoryAdapter localTransactionRepositoryAdapter;
    private final InvoiceSigner invoiceSigner;
    private final InvoiceSigningKeys invoiceSigningKeys;

    /**
     * The PLATFORM administrator (2026-10-03). Before: any token whose {@code iss} ends with
     * {@code realms/admin} — including an Application or a job identity of the {@code graal-admin}
     * tenant, without the {@code platform-admin} role. Guard: {@code PlatformAdministratorOnlyTest}.
     */
    private Mono<Boolean> isAdmin() {
        return this.rbacService.isPlatformAdministrator();
    }

    @Override
    public Mono<Blob> downloadInvoiceById(Tenant tenant, String invoiceId) {
        // No permission check (2026-10-05, ReadsRequireAPermissionTest): any member could download the tenant's
        // invoices. /tenant/admin, like reading them. An invoice without a document gets its PDF rendered here.
        return asTenantAdministrator(tenant, Mono.defer(() -> this.invoiceRepositoryAdapter.downloadInvoiceById(tenant, invoiceId)))
                .flatMap(blob -> blob.getMetadata() != null ? Mono.just(blob)
                        : this.invoiceRepositoryAdapter.findInvoiceById(tenant, invoiceId)
                        .flatMap(invoice -> renderStored(tenant, invoice)));
    }

    /** The PDF of an invoice already in the database, rendered from its lines, then kept. */
    private Mono<Blob> renderStored(Tenant tenant, Invoice invoice) {
        log.info("Rendering the missing document of invoice {} ({})", invoice.getId(), tenant.getId());
        Mono<Invoice> credited = invoice.isCreditNote() && invoice.getCreditedInvoiceId() != null
                ? this.invoiceRepositoryAdapter.findInvoiceById(tenant, invoice.getCreditedInvoiceId())
                        .doOnNext(original -> invoice.setCreditedInvoiceIssuedAt(original.getCreated())).defaultIfEmpty(invoice)
                : Mono.just(invoice);
        return credited.then(Mono.zip(
                        this.invoiceRepositoryAdapter.findInvoiceItems(tenant, invoice).collectList(),
                        firstSubscription(tenant),
                        favoritePaymentMethod(tenant))
                .flatMap(zip -> render(tenant, invoice, zip.getT1(), zip.getT2().orElse(null), zip.getT3()))
                .flatMap(blob -> this.invoiceRepositoryAdapter.uploadInvoice(tenant, invoice, blob).thenReturn(blob)));
    }

    @Override
    public Mono<Page<Invoice>> findInvoices(Tenant tenant, Pageable pageable, Optional<String> status) {
        // Reading reserved to /tenant/admin (2026-10-05, ReadsRequireAPermissionTest): a member with NO assignment
        // could read the tenant's invoices.
        return isAdmin()
                .flatMap(isAdmin -> isAdmin ?
                        this.invoiceRepositoryAdapter.findAllInvoices(pageable, status) :
                        asTenantAdministrator(tenant, Mono.defer(() -> this.invoiceRepositoryAdapter.findInvoices(tenant, pageable, status))));
    }

    @Override
    public Mono<Invoice> findInvoiceByInvoiceId(Tenant tenant, String id) {
        return asTenantAdministrator(tenant, Mono.defer(() -> this.invoiceRepositoryAdapter.findInvoiceById(tenant, id)));
    }

    private <T> Mono<T> asTenantAdministrator(Tenant tenant, Mono<T> work) {
        return this.rbacService.doIfPermission(tenant, graal.systems.security.rbac.CommonActions.TENANT, tenant.getId(), graal.systems.security.rbac.CommonActions.TENANT_ADMIN, work);
    }

    @Override
    public Flux<Invoice> findUnpaidInvoices(Tenant tenant) {
        return this.invoiceRepositoryAdapter.findUnpaidInvoices(tenant);
    }

    /** Access control stays first: only the platform administrator issues an invoice. */
    @Override
    public Mono<Invoice> createInvoice(Tenant tenant, Optional<YearMonth> yearMonth) {
        return isAdmin()
                .flatMap(isAdmin -> {
                    if (isAdmin) {
                        return adminCreateInvoice(tenant, yearMonth);
                    }
                    return Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException());
                });
    }

    public Mono<Invoice> adminCreateInvoice(Tenant tenant, Optional<YearMonth> yearMonth) {
        return issue(tenant, yearMonth, false);
    }

    /**
     * The invoice of month {@code month} issued AUTOMATICALLY ({@link MonthlyInvoiceIssuer}, ADR 0089): the same
     * path
     * as {@code POST /invoices?month=} — same lines, same sequence, same signed PDF, same email, same refusal of a
     * second invoice for the month (400 {@code INVOICE_ALREADY_EXISTS}) — without a caller check (the issuer runs
     * under
     * the system identity), with one difference: <strong>nothing to bill, nothing issued</strong>. Without a priced
     * line
     * (no usage, or no price for what was consumed) or for a zero total excluding tax, the result is EMPTY and
     * no number is drawn from the sequence. {@code POST /invoices}, for its part, issues a €0 invoice in that case
     * (unchanged behavior: it is an explicit action by the administrator).
     */
    public Mono<Invoice> issueMonthlyInvoice(Tenant tenant, YearMonth month) {
        return issue(tenant, Optional.of(month), true);
    }

    private Mono<Invoice> issue(Tenant tenant, Optional<YearMonth> yearMonth, boolean skipWhenNothingToInvoice) {
        Instant now = this.instantFactory.now();
        YearMonth month = yearMonth.orElseGet(() -> YearMonth.from(now.atOffset(ZoneOffset.UTC)));
        Instant from = month.atDay(1).atTime(LocalTime.MIN).toInstant(ZoneOffset.UTC);
        // The period ends at the last millisecond of the month: a PostgreSQL `timestamp` keeps the
        // microsecond, and LocalTime.MAX (nanoseconds) would be rounded to the following month.
        Instant to = month.plusMonths(1).atDay(1).atTime(LocalTime.MIN).toInstant(ZoneOffset.UTC).minusMillis(1);

        Invoice invoice = new Invoice();
        invoice.setCreated(now.truncatedTo(ChronoUnit.MILLIS));
        invoice.setUpdated(invoice.getCreated());
        invoice.setStartPeriod(from);
        invoice.setEndPeriod(to);
        invoice.setStatus("UNPAID");
        invoice.setTenantId(tenant.getId());
        invoice.setDaysUntilDue(invoice.getCreated().plus(Constants.DAYS_UNTIL_DUE, ChronoUnit.DAYS));

        TransactionalOperator transactional = TransactionalOperator.create(this.transactionManager);
        return this.invoiceRepositoryAdapter.findInvoiceForPeriod(tenant, from)
                .flatMap(existing -> Mono.<Invoice>error(StandardErrorCodes.INVOICE_ALREADY_EXISTS.wrapAsException(existing.getId())))
                .switchIfEmpty(Mono.defer(() -> Mono.zip(
                                this.usageRepositoryAdapter.getUsageFor(tenant, Map.of(), from, to)
                                        .defaultIfEmpty(List.of()),
                                this.priceRepositoryAdapter.findPrices(tenant).collectList(),
                                firstSubscription(tenant),
                                favoritePaymentMethod(tenant))
                        .flatMap(zip -> {
                            Map<Tuple2<ProductType, String>, Price> prices = zip.getT2().stream()
                                    .collect(Collectors.toMap(p -> Tuples.of(p.getProductType(), p.getProductReference()), p -> p, (a, b) -> a));
                            List<InvoiceItem> items = new ArrayList<>();
                            MonetaryAmount subTotal = items(zip.getT1(), prices, items);
                            if (skipWhenNothingToInvoice && (items.isEmpty() || subTotal.isZero())) {
                                log.info("No invoice for tenant {} ({}): nothing to invoice ({} priced lines, subtotal {})",
                                        tenant.getId(), month, items.size(), subTotal);
                                return Mono.<Invoice>empty();
                            }
                            invoice.setSubTotal(subTotal);
                            invoice.setTaxesTotal(round(subTotal.multiply(Constants.DEFAULT_VAT_PERCENTAGE)));
                            invoice.setTotal(invoice.getSubTotal().add(invoice.getTaxesTotal()));
                            Subscription subscription = zip.getT3().orElse(null);
                            PaymentMethod paymentMethod = zip.getT4();
                            // D7 (ADR 0098): the number and the issue date are drawn TOGETHER, under the sequence
                            // lock and in the transaction that writes the invoice — numbers in date order, no
                            // gap on rollback, no duplicate between simultaneous issues.
                            Mono<Invoice> issued = nextNumber()
                                    .flatMap(number -> {
                                        invoice.setId(number.value());
                                        invoice.setCreated(number.issuedAt());
                                        invoice.setUpdated(number.issuedAt());
                                        invoice.setDaysUntilDue(number.issuedAt().plus(Constants.DAYS_UNTIL_DUE, ChronoUnit.DAYS));
                                        return render(tenant, invoice, items, subscription, paymentMethod);
                                    })
                                    .flatMap(blob -> this.invoiceRepositoryAdapter.createInvoice(tenant, invoice)
                                            .then(this.invoiceRepositoryAdapter.createInvoiceItems(tenant, invoice, items))
                                            .then(this.invoiceRepositoryAdapter.uploadInvoice(tenant, invoice, blob))
                                            .thenReturn(invoice))
                                    .as(transactional::transactional);
                            return issued.flatMap(i -> {
                                log.info("Invoice {} issued for tenant {} ({}, {} lines, total {})", i.getId(), tenant.getId(), month,
                                        items.size(), i.getTotal());
                                if (subscription == null || subscription.getContact() == null) {
                                    return Mono.just(i);
                                }
                                return this.messageSenderAdapter.sendBillingNotificationMail(tenant, subscription, i, paymentMethod)
                                        .onErrorResume(error -> {
                                            log.error("Billing notification of invoice {} not sent ({})", i.getId(), tenant.getId(), error);
                                            return Mono.empty();
                                        })
                                        .thenReturn(i);
                            });
                        })));
    }

    /**
     * The next number of the single sequence of invoices AND credit notes ({@link InvoiceNumber}, D7), dated under
     * its
     * lock. To be called in the transaction that writes the document.
     */
    private Mono<InvoiceNumber> nextNumber() {
        return this.identifierGeneratorRepositoryAdapter.nextInvoiceNumber(() -> this.instantFactory.now().truncatedTo(ChronoUnit.MILLIS))
                .switchIfEmpty(Mono.error(StandardErrorCodes.INVOICE_GENERATION_FAILED.wrapAsException("no invoice sequence")));
    }

    private Mono<Optional<Subscription>> firstSubscription(Tenant tenant) {
        return this.subscriptionRepositoryAdapter.findSubscriptions(tenant).next()
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty());
    }

    /** The favorite payment method, or an empty one (the invoice then says "par virement"). */
    private Mono<PaymentMethod> favoritePaymentMethod(Tenant tenant) {
        return this.paymentMethodManagerInputPort.findFavoriteOrRandomValidPaymentMethod(tenant)
                .onErrorResume(e -> Mono.just(new PaymentMethod()))
                .defaultIfEmpty(new PaymentMethod());
    }

    private Mono<Blob> render(Tenant tenant, Invoice invoice, List<InvoiceItem> items, Subscription subscription, PaymentMethod paymentMethod) {
        InvoicePdfRenderer.Model model = new InvoicePdfRenderer.Model(tenant, invoice, items, subscription, paymentMethod,
                this.billingProperties.getUs(), this.billingProperties.toBankTransfer(), this.billingProperties.getSepaCreditorIdentifier(),
                this.billingProperties.getIssuerSiren(), this.billingProperties.getIssuerEmail());
        // PDF/A-3 + Factur-X XML, then PAdES signature as an incremental update (ADR 0038).
        String reason = (invoice.isCreditNote() ? "Credit note " : "Invoice ") + invoice.getId() + " issued by graal";
        return this.invoiceSigningKeys.current()
                .flatMap(key -> Blocking.call(() -> this.invoiceSigner.sign(this.invoicePdfRenderer.render(model), key,
                        invoice.getCreated() == null ? this.instantFactory.now() : invoice.getCreated(), reason)))
                .map(bytes -> {
                    BlobMetadata metadata = new BlobMetadata();
                    metadata.setContentType(MimeTypeUtils.parseMimeType("application/pdf"));
                    metadata.setFilename((invoice.isCreditNote() ? "credit-note-" : "invoice-") + invoice.getId() + ".pdf");
                    metadata.setSize((long) bytes.length);
                    return (Blob) new BytesBlob(metadata, bytes);
                });
    }

    /**
     * One line per consumed and priced product (the computation of the old template); a product without a price
     * is logged and not billed. Returns the total excluding tax.
     */
    static MonetaryAmount items(List<UsageForTypeAndReference> usages, Map<Tuple2<ProductType, String>, Price> prices, List<InvoiceItem> items) {
        MonetaryAmount total = zero();
        for (UsageForTypeAndReference usage : usages) {
            Price price = prices.get(Tuples.of(usage.getProductType(), usage.getProductReference()));
            if (price == null) {
                log.error("Price not found for {}/{}: usage not invoiced", usage.getProductType(), usage.getProductReference());
                continue;
            }
            MonetaryAmount base = switch (price.getProductType()) {
                // Instance prices are monthly, usage is counted per minute
                case INSTANCE -> price.getAmount().divide(BigDecimal.valueOf(Constants.MINUTES_IN_MONTH));
                // Egress traffic and logs: per GB
                case EGRESS, LOGS -> price.getAmount();
                case SUPPORT -> price.getAmount();
            };
            BigDecimal quantity = usage.getTotal() == null ? BigDecimal.ZERO : usage.getTotal();
            MonetaryAmount line = round(base.multiply(quantity));
            InvoiceItem item = new InvoiceItem();
            item.setId(UUID.randomUUID().toString());
            item.setTotal(line);
            item.setPrice(price.getAmount());
            item.setQuantity(quantity);
            item.setProductReference(usage.getProductReference());
            item.setProductType(usage.getProductType());
            items.add(item);
            total = total.add(line);
        }
        return total;
    }

    private static MonetaryAmount zero() {
        return Monetary.getDefaultAmountFactory()
                .setCurrency(Constants.DEFAULT_CURRENCY)
                .setNumber(BigDecimal.ZERO)
                .setContext(Constants.DEFAULT_MONETARY_CONTEXT)
                .create();
    }

    /** To the cent: what is printed is what is written and what is paid. */
    static MonetaryAmount round(MonetaryAmount amount) {
        BigDecimal value = amount.getNumber().numberValueExact(BigDecimal.class)
                .setScale(amount.getCurrency().getDefaultFractionDigits(), RoundingMode.HALF_UP);
        return Monetary.getDefaultAmountFactory()
                .setCurrency(amount.getCurrency())
                .setNumber(value)
                .setContext(Constants.DEFAULT_MONETARY_CONTEXT)
                .create();
    }

    /**
     * {@code DELETE /invoices/{id}}: an ISSUED invoice can no longer be deleted (L01 wave 2, ADR 0038). Every
     * invoice carries a number of the continuous sequence as soon as it is issued (CGI ann. II art. 242 nonies A):
     * deleting it left a gap. It is canceled with a credit note ({@link #cancelInvoice}); here, 400
     * {@code INVOICE_ISSUED} which says so. Platform administrator only (403 otherwise), 404 if absent.
     */
    @Override
    public Mono<Invoice> deleteInvoiceByInvoiceId(Tenant tenant, String invoiceId) {
        return isAdmin().flatMap(isAdmin -> {
            if (!isAdmin) {
                return Mono.<Invoice>error(StandardErrorCodes.UNAUTHORIZED.wrapAsException());
            }
            return this.invoiceRepositoryAdapter.findInvoiceById(tenant, invoiceId)
                    .flatMap(invoice -> Mono.<Invoice>error(isPaid(invoice)
                            ? StandardErrorCodes.INVOICE_ALREADY_PAID.wrapAsException(invoiceId)
                            : StandardErrorCodes.INVOICE_ISSUED.wrapAsException(invoiceId, invoiceId)));
        });
    }

    /**
     * {@code POST /invoices/{id}/credit-notes} (ADR 0038): cancels an issued invoice with a CREDIT NOTE, numbered
     * in the SAME sequence as invoices ({@code GS-<year>-<rank>}, D7, ADR 0098) — no gap. The credit note repeats
     * the lines
     * as negatives, its PDF says "Credit … annule la facture …" (type 381 in the Factur-X XML); the invoice moves to
     * {@code CANCELLED} and carries the id of the credit note; its still-open transactions are canceled (a direct
     * debit
     * not yet presented is no longer sent, a manual settlement is refused). A PAID invoice can be canceled too:
     * the credit note then carries {@code REFUND_DUE} (the refund is made outside graal). Number, credit note,
     * lines,
     * PDF and state changes: a single transaction. Platform administrator only.
     */
    @Override
    public Mono<Invoice> cancelInvoice(Tenant tenant, String invoiceId) {
        return isAdmin().flatMap(isAdmin -> {
            if (!isAdmin) {
                return Mono.<Invoice>error(StandardErrorCodes.UNAUTHORIZED.wrapAsException());
            }
            return this.invoiceRepositoryAdapter.findInvoiceById(tenant, invoiceId)
                    .flatMap(original -> {
                        if (original.isCreditNote()) {
                            return Mono.<Invoice>error(StandardErrorCodes.INVOICE_NOT_PAYABLE.wrapAsException(invoiceId, "a credit note is not cancelled"));
                        }
                        if ("CANCELLED".equalsIgnoreCase(original.getStatus())) {
                            return Mono.<Invoice>error(StandardErrorCodes.INVOICE_CANCELLED.wrapAsException(invoiceId));
                        }
                        return issueCreditNote(tenant, original);
                    });
        });
    }

    private Mono<Invoice> issueCreditNote(Tenant tenant, Invoice original) {
        Instant now = this.instantFactory.now().truncatedTo(ChronoUnit.MILLIS);
        TransactionalOperator transactional = TransactionalOperator.create(this.transactionManager);
        Invoice credit = new Invoice();
        credit.setKind(Invoice.CREDIT_NOTE);
        credit.setCreditedInvoiceId(original.getId());
        credit.setCreditedInvoiceIssuedAt(original.getCreated());
        credit.setCreated(now);
        credit.setUpdated(now);
        credit.setStartPeriod(original.getStartPeriod());
        credit.setEndPeriod(original.getEndPeriod());
        credit.setDaysUntilDue(now);
        credit.setTenantId(tenant.getId());
        credit.setStatus(isPaid(original) ? "REFUND_DUE" : "ISSUED");
        credit.setSubTotal(original.getSubTotal().negate());
        credit.setTaxesTotal(original.getTaxesTotal().negate());
        credit.setTotal(original.getTotal().negate());
        return Mono.zip(
                        this.invoiceRepositoryAdapter.findInvoiceItems(tenant, original).collectList(),
                        firstSubscription(tenant),
                        favoritePaymentMethod(tenant))
                .flatMap(zip -> {
                    List<InvoiceItem> items = zip.getT1().stream().map(InvoiceManager::negated).toList();
                    return nextNumber()
                            .flatMap(number -> {
                                credit.setId(number.value());
                                credit.setCreated(number.issuedAt());
                                credit.setUpdated(number.issuedAt());
                                credit.setDaysUntilDue(number.issuedAt());
                                original.setStatus("CANCELLED");
                                original.setCreditNoteId(number.value());
                                original.setUpdated(number.issuedAt());
                                return render(tenant, credit, items, zip.getT2().orElse(null), zip.getT3());
                            })
                            .flatMap(blob -> this.invoiceRepositoryAdapter.createInvoice(tenant, credit)
                                    .then(this.invoiceRepositoryAdapter.createInvoiceItems(tenant, credit, items))
                                    .then(this.invoiceRepositoryAdapter.uploadInvoice(tenant, credit, blob))
                                    .then(this.invoiceRepositoryAdapter.updateInvoice(tenant, original))
                                    .then(this.localTransactionRepositoryAdapter.cancelOpenTransactions(tenant, original.getId(), now))
                                    .thenReturn(credit))
                            .as(transactional::transactional);
                })
                .doOnNext(c -> log.info("Invoice {} of tenant {} cancelled by credit note {}", original.getId(), tenant.getId(), c.getId()));
    }

    private static InvoiceItem negated(InvoiceItem item) {
        InvoiceItem copy = new InvoiceItem();
        copy.setId(UUID.randomUUID().toString());
        copy.setProductType(item.getProductType());
        copy.setProductReference(item.getProductReference());
        copy.setQuantity(item.getQuantity());
        copy.setPrice(item.getPrice());
        copy.setTotal(item.getTotal().negate());
        return copy;
    }

    static boolean isPaid(Invoice invoice) {
        return "PAID".equalsIgnoreCase(invoice.getStatus());
    }

    @Override
    public Mono<Invoice> updateInvoice(Tenant tenant, Invoice oldInvoice, Invoice newInvoice) {
        return isAdmin().flatMap(isAdmin -> {
            if (isAdmin) {
                Instant now = this.instantFactory.now();
                newInvoice.setUpdated(now);
                return this.invoiceRepositoryAdapter.updateInvoice(tenant, newInvoice);
            }
            return Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException());
        });
    }
}
