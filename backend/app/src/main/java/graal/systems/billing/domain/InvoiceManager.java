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
 * Factures : génération, lecture, téléchargement du PDF, mise à jour par un administrateur.
 *
 * <p><b>La génération revient (lot L01, 2026-10-10, ADR 0037)</b>, coupée en 501
 * {@code billing.invoice-generation} depuis le retrait d'iText (AGPLv3, R3.1, 2026-09-30). Le PDF est
 * dessiné par {@link InvoicePdfRenderer} (Apache PDFBox). {@code POST /invoices?month=YYYY-MM}, par
 * l'administrateur de la plateforme : les usages du mois, valorisés par la grille de prix comme
 * l'ancien calcul (instance : prix mensuel / minutes d'un mois × minutes ; trafic et journaux : prix
 * au Go × Go), TVA à 20 %, échéance à {@value Constants#DAYS_UNTIL_DUE} jours, numéro tiré de la séquence
 * {@code s_billing.identifier} ({@code GS<n>}). Numéro, facture, lignes et PDF sont écrits dans UNE
 * transaction : un échec ne consomme pas de numéro (la séquence doit rester continue, CGI ann. II
 * art. 242 nonies A). Une seconde facture pour le même mois et le même locataire est refusée
 * (400 {@code INVOICE_ALREADY_EXISTS}).</p>
 *
 * <p>Une facture SANS document (écrite avant ce lot, ou à la main) se télécharge quand même : son PDF
 * est rendu à la première demande, puis gardé. Le 501 de la génération n'existe plus.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class InvoiceManager implements InvoiceManagerInputPort {

    private final graal.systems.security.rbac.RbacService rbacService;

    /** Ancien nom de la fonction coupée (501 jusqu'au 2026-10-10), gardé pour les journaux. */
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
     * L'administrateur de la PLATEFORME (2026-10-03). Avant : tout jeton dont {@code iss} finit par
     * {@code realms/admin} — une Application ou une identité de job du locataire {@code graal-admin}
     * comprises, sans le rôle {@code platform-admin}. Garde : {@code PlatformAdministratorOnlyTest}.
     */
    private Mono<Boolean> isAdmin() {
        return this.rbacService.isPlatformAdministrator();
    }

    @Override
    public Mono<Blob> downloadInvoiceById(Tenant tenant, String invoiceId) {
        // Aucun contrôle de droit (2026-10-05, ReadsRequireAPermissionTest) : tout membre téléchargeait les factures
        // du locataire. /tenant/admin, comme leur lecture. Une facture sans document voit son PDF rendu ici.
        return asTenantAdministrator(tenant, Mono.defer(() -> this.invoiceRepositoryAdapter.downloadInvoiceById(tenant, invoiceId)))
                .flatMap(blob -> blob.getMetadata() != null ? Mono.just(blob)
                        : this.invoiceRepositoryAdapter.findInvoiceById(tenant, invoiceId)
                        .flatMap(invoice -> renderStored(tenant, invoice)));
    }

    /** Le PDF d'une facture déjà en base, rendu depuis ses lignes, puis gardé. */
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
        // Lecture réservée à /tenant/admin (2026-10-05, ReadsRequireAPermissionTest) : un membre SANS affectation
        // lisait les factures du locataire.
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

    /** Le contrôle d'accès reste en tête : seul l'administrateur de la plateforme émet une facture. */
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
     * La facture du mois {@code month} émise AUTOMATIQUEMENT ({@link MonthlyInvoiceIssuer}, ADR 0089) : le même chemin
     * que {@code POST /invoices?month=} — mêmes lignes, même séquence, même PDF signé, même courriel, même refus d'une
     * seconde facture du mois (400 {@code INVOICE_ALREADY_EXISTS}) — sans contrôle d'appelant (l'émetteur tourne sous
     * l'identité système), à une différence près : <strong>rien à facturer, rien d'émis</strong>. Sans ligne tarifée
     * (aucun usage, ou aucun prix pour ce qui a été consommé) ou pour un total hors taxes nul, le résultat est VIDE et
     * aucun numéro n'est tiré de la séquence. {@code POST /invoices}, lui, émet une facture à 0 € dans ce cas
     * (comportement inchangé : c'est un geste explicite de l'administrateur).
     */
    public Mono<Invoice> issueMonthlyInvoice(Tenant tenant, YearMonth month) {
        return issue(tenant, Optional.of(month), true);
    }

    private Mono<Invoice> issue(Tenant tenant, Optional<YearMonth> yearMonth, boolean skipWhenNothingToInvoice) {
        Instant now = this.instantFactory.now();
        YearMonth month = yearMonth.orElseGet(() -> YearMonth.from(now.atOffset(ZoneOffset.UTC)));
        Instant from = month.atDay(1).atTime(LocalTime.MIN).toInstant(ZoneOffset.UTC);
        // La fin de période est la dernière milliseconde du mois : un `timestamp` PostgreSQL garde la
        // microseconde, et LocalTime.MAX (nanosecondes) serait arrondi au mois suivant.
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
                            // D7 (ADR 0098) : le numéro et la date d'émission sont tirés ENSEMBLE, sous le verrou de la
                            // séquence et dans la transaction qui écrit la facture — numéros dans l'ordre des dates, aucun
                            // trou au rollback, aucun doublon entre émissions simultanées.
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
     * Le numéro suivant de la séquence unique des factures ET des avoirs ({@link InvoiceNumber}, D7), daté sous son
     * verrou. À appeler dans la transaction qui écrit le document.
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

    /** Le moyen de paiement favori, ou un moyen vide (la facture dit alors « par virement »). */
    private Mono<PaymentMethod> favoritePaymentMethod(Tenant tenant) {
        return this.paymentMethodManagerInputPort.findFavoriteOrRandomValidPaymentMethod(tenant)
                .onErrorResume(e -> Mono.just(new PaymentMethod()))
                .defaultIfEmpty(new PaymentMethod());
    }

    private Mono<Blob> render(Tenant tenant, Invoice invoice, List<InvoiceItem> items, Subscription subscription, PaymentMethod paymentMethod) {
        InvoicePdfRenderer.Model model = new InvoicePdfRenderer.Model(tenant, invoice, items, subscription, paymentMethod,
                this.billingProperties.getUs(), this.billingProperties.toBankTransfer(), this.billingProperties.getSepaCreditorIdentifier(),
                this.billingProperties.getIssuerSiren(), this.billingProperties.getIssuerEmail());
        // PDF/A-3 + XML Factur-X, puis signature PAdES en mise à jour incrémentale (ADR 0038).
        String reason = (invoice.isCreditNote() ? "Avoir " : "Facture ") + invoice.getId() + " émis par graal";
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
     * Une ligne par produit consommé et tarifé (le calcul de l'ancien gabarit) ; un produit sans prix
     * est journalisé et non facturé. Rend le total hors taxes.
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
                // Les prix d'instance sont mensuels, l'usage compté à la minute
                case INSTANCE -> price.getAmount().divide(BigDecimal.valueOf(Constants.MINUTES_IN_MONTH));
                // Trafic sortant et journaux : au Go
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

    /** Au centime : ce qui est imprimé est ce qui est écrit et ce qui est payé. */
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
     * {@code DELETE /invoices/{id}} : une facture ÉMISE ne se supprime plus (L01 vague 2, ADR 0038). Toute
     * facture porte un numéro de la séquence continue dès son émission (CGI ann. II art. 242 nonies A) :
     * la supprimer laissait un trou. Elle s'annule par un avoir ({@link #cancelInvoice}) ; ici, 400
     * {@code INVOICE_ISSUED} qui le dit. Administrateur de la plateforme seul (403 sinon), 404 si absente.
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
     * {@code POST /invoices/{id}/credit-notes} (ADR 0038) : annule une facture émise par un AVOIR, numéroté
     * dans la MÊME séquence que les factures ({@code GS-<année>-<rang>}, D7, ADR 0098) — aucun trou. L'avoir reprend les lignes en négatif, son PDF dit
     * « Avoir … annule la facture … » (type 381 dans le XML Factur-X) ; la facture passe {@code CANCELLED}
     * et porte l'identifiant de l'avoir ; ses transactions encore ouvertes sont annulées (un prélèvement
     * non encore présenté ne part plus, un règlement à la main est refusé). Une facture PAYÉE s'annule aussi :
     * l'avoir porte alors {@code REFUND_DUE} (le remboursement se fait hors graal). Numéro, avoir, lignes,
     * PDF et changements d'état : une seule transaction. Administrateur de la plateforme seul.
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
