package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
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
import graal.systems.billing.Subscription;
import graal.systems.billing.UsageForTypeAndReference;
import graal.systems.billing.adapter.IdentifierGeneratorRepositoryAdapter;
import graal.systems.billing.adapter.InvoiceRepositoryAdapter;
import graal.systems.billing.adapter.MessageSenderAdapter;
import graal.systems.billing.adapter.PriceRepositoryAdapter;
import graal.systems.billing.adapter.SubscriptionRepositoryAdapter;
import graal.systems.billing.adapter.UsageRepositoryAdapter;
import graal.systems.billing.port.PaymentMethodManagerInputPort;
import graal.systems.core.Blob;
import graal.systems.core.BytesBlob;
import graal.systems.core.Company;
import graal.systems.core.Contact;
import graal.systems.core.InPersonDetails;
import graal.systems.core.PaymentMethod;
import graal.systems.core.ProductType;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.RbacService;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.ReactiveTransaction;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import javax.money.Monetary;
import javax.money.MonetaryAmount;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * La génération d'une facture et de son PDF (L01, 2026-10-10, ADR 0037), sans base : les ports sont
 * simulés, le rendu PDFBox est réel, et le PDF produit est RELU (PDFBox {@code PDFTextStripper}) : le
 * numéro, la période et les montants imprimés sont ceux de la facture écrite.
 */
class InvoiceGenerationTest {

    /** Un gestionnaire de transactions qui ne fait rien : la transaction réelle est prouvée par le contexte. */
    static final ReactiveTransactionManager NO_TRANSACTION = new ReactiveTransactionManager() {
        @Override
        public Mono<ReactiveTransaction> getReactiveTransaction(TransactionDefinition definition) {
            return Mono.just(new ReactiveTransaction() {
                @Override
                public boolean isNewTransaction() {
                    return true;
                }

                @Override
                public void setRollbackOnly() {
                }

                @Override
                public boolean isRollbackOnly() {
                    return false;
                }

                @Override
                public boolean isCompleted() {
                    return false;
                }
            });
        }

        @Override
        public Mono<Void> commit(ReactiveTransaction transaction) {
            return Mono.empty();
        }

        @Override
        public Mono<Void> rollback(ReactiveTransaction transaction) {
            return Mono.empty();
        }
    };

    private final InvoiceRepositoryAdapter invoices = mock(InvoiceRepositoryAdapter.class);
    private final UsageRepositoryAdapter usages = mock(UsageRepositoryAdapter.class);
    private final PriceRepositoryAdapter prices = mock(PriceRepositoryAdapter.class);
    private final SubscriptionRepositoryAdapter subscriptions = mock(SubscriptionRepositoryAdapter.class);
    private final PaymentMethodManagerInputPort paymentMethods = mock(PaymentMethodManagerInputPort.class);
    private final IdentifierGeneratorRepositoryAdapter identifiers = mock(IdentifierGeneratorRepositoryAdapter.class);
    private final MessageSenderAdapter messages = mock(MessageSenderAdapter.class);
    private final graal.systems.billing.adapter.LocalTransactionRepositoryAdapter transactions = mock(graal.systems.billing.adapter.LocalTransactionRepositoryAdapter.class);
    private final Instant now = Instant.parse("2026-10-02T09:30:00Z");
    private final Tenant tenant = new Tenant();
    private BillingProperties properties;
    private InvoiceManager manager;

    @BeforeEach
    void before() {
        this.tenant.setId("energie-demo");
        this.tenant.setName("Energie");
        this.properties = new BillingProperties();
        this.properties.getUs().setName("Opérateur graal SAS");
        this.properties.getUs().setAddress("1 rue de la Paix");
        this.properties.getUs().setPostalCode("75002");
        this.properties.getUs().setCity("Paris");
        this.properties.getUs().setVatId("FR00123456789");
        this.properties.setIssuerSiren("123456789");
        this.properties.setIssuerEmail("facturation@graal.test");
        this.properties.getBank().setIban("FR7630006000011234567890189");
        this.properties.getBank().setBic("AGRIFRPP");
        RbacService rbac = mock(RbacService.class);
        when(rbac.isPlatformAdministrator()).thenReturn(Mono.just(true));
        this.manager = new InvoiceManager(rbac, this.invoices, () -> this.now, this.usages, this.prices, this.subscriptions,
                this.paymentMethods, this.identifiers, this.messages, new InvoicePdfRenderer(), this.properties, NO_TRANSACTION,
                this.transactions, new InvoiceSigner(), TestSigning.keys(this.properties));

        when(this.invoices.findInvoiceForPeriod(eq(this.tenant), any())).thenReturn(Mono.empty());
        when(this.invoices.createInvoice(eq(this.tenant), any())).thenAnswer(a -> Mono.just(a.getArgument(1)));
        when(this.invoices.createInvoiceItems(eq(this.tenant), any(), any())).thenReturn(Mono.empty());
        when(this.invoices.uploadInvoice(eq(this.tenant), any(), any())).thenReturn(Mono.empty());
        when(this.identifiers.nextInvoiceNumber(any())).thenAnswer(a -> Mono.just(InvoiceNumber.of(2026, 42, a.<Supplier<Instant>>getArgument(0).get())));
        when(this.messages.sendBillingNotificationMail(any(), any(), any(), any())).thenReturn(Mono.empty());
        PaymentMethod transfer = new PaymentMethod();
        transfer.setDetails(new InPersonDetails());
        when(this.paymentMethods.findFavoriteOrRandomValidPaymentMethod(this.tenant)).thenReturn(Mono.just(transfer));

        Subscription subscription = new Subscription();
        Company company = new Company();
        company.setName("Énergie Démo SA");
        company.setCity("Lyon");
        subscription.setCompany(company);
        Contact contact = new Contact();
        contact.setFirstName("Claire");
        contact.setEmail("claire@energie.test");
        subscription.setContact(contact);
        when(this.subscriptions.findSubscriptions(this.tenant)).thenReturn(Flux.just(subscription));

        // Un mois entier d'instance à 120 EUR/mois, et 10 Go sortants à 0,12 EUR/Go.
        when(this.prices.findPrices(this.tenant)).thenReturn(Flux.just(
                price(ProductType.INSTANCE, "m5.large", "120.00"),
                price(ProductType.EGRESS, "internet", "0.12")));
        when(this.usages.getUsageFor(eq(this.tenant), anyMap(), any(), any())).thenReturn(Mono.just(List.of(
                usage(ProductType.INSTANCE, "m5.large", Constants.MINUTES_IN_MONTH),
                usage(ProductType.EGRESS, "internet", 10),
                usage(ProductType.LOGS, "sans-prix", 5))));
    }

    private static Price price(ProductType type, String reference, String amount) {
        Price price = new Price();
        price.setId(type + "-" + reference);
        price.setProductType(type);
        price.setProductReference(reference);
        price.setAmount(eur(amount));
        return price;
    }

    private static UsageForTypeAndReference usage(ProductType type, String reference, long quantity) {
        UsageForTypeAndReference usage = new UsageForTypeAndReference();
        usage.setProductType(type);
        usage.setProductReference(reference);
        usage.setTotal(BigDecimal.valueOf(quantity));
        return usage;
    }

    private static MonetaryAmount eur(String amount) {
        return Monetary.getDefaultAmountFactory().setCurrency("EUR").setNumber(new BigDecimal(amount))
                .setContext(Constants.DEFAULT_MONETARY_CONTEXT).create();
    }

    @Test
    @DisplayName("une facture de septembre : lignes valorisées, totaux au centime, numéro de la séquence, PDF écrit dans la même chaîne")
    void anInvoiceIsComputedNumberedAndRendered() throws Exception {
        Invoice invoice = this.manager.createInvoice(this.tenant, Optional.of(YearMonth.of(2026, 9))).block();

        assertThat(invoice).isNotNull();
        assertThat(invoice.getId()).isEqualTo("GS-2026-0042");
        assertThat(invoice.getStatus()).isEqualTo("UNPAID");
        assertThat(invoice.getStartPeriod()).isEqualTo(Instant.parse("2026-09-01T00:00:00Z"));
        assertThat(invoice.getEndPeriod()).isEqualTo(Instant.parse("2026-09-30T23:59:59.999Z"));
        assertThat(invoice.getSubTotal().getNumber().numberValue(BigDecimal.class)).isEqualByComparingTo("121.20");
        assertThat(invoice.getTaxesTotal().getNumber().numberValue(BigDecimal.class)).isEqualByComparingTo("24.24");
        assertThat(invoice.getTotal().getNumber().numberValue(BigDecimal.class)).isEqualByComparingTo("145.44");
        assertThat(invoice.getDaysUntilDue()).isEqualTo(Instant.parse("2026-11-01T09:30:00Z"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<InvoiceItem>> items = ArgumentCaptor.forClass(List.class);
        verify(this.invoices).createInvoiceItems(eq(this.tenant), eq(invoice), items.capture());
        assertThat(items.getValue()).as("le produit sans prix n'est pas facturé").hasSize(2);
        ArgumentCaptor<Blob> blob = ArgumentCaptor.forClass(Blob.class);
        verify(this.invoices).uploadInvoice(eq(this.tenant), eq(invoice), blob.capture());
        assertThat(blob.getValue().getMetadata().getFilename()).isEqualTo("invoice-GS-2026-0042.pdf");
        assertThat(blob.getValue().getMetadata().getContentType().toString()).isEqualTo("application/pdf");
        verify(this.messages).sendBillingNotificationMail(eq(this.tenant), any(), eq(invoice), any());

        String text = text(((BytesBlob) blob.getValue()).getData());
        assertThat(text).contains("FACTURE").contains("N° GS-2026-0042")
                .contains("Période : du 01/09/2026 au 30/09/2026")
                .contains("Énergie Démo SA")
                .contains("Opérateur graal SAS")
                .contains("Total HT").contains("121,20 EUR")
                .contains("TVA 20 %").contains("24,24 EUR")
                .contains("Total TTC").contains("145,44 EUR")
                .contains("Référence de virement à indiquer : GS-2026-0042")
                .contains("FR76 3000 6000 0112 3456 7890 189")
                .contains("Calcul m5.large").contains("43 200 min")
                .contains("Trafic sortant internet");
        assertThat(blob.getValue().getMetadata().getSize()).isEqualTo((long) ((BytesBlob) blob.getValue()).getData().length);
    }

    @Test
    @DisplayName("une facture existe déjà pour le mois : 400 INVOICE_ALREADY_EXISTS, aucun numéro tiré")
    void aSecondInvoiceForTheMonthIsRefused() {
        Invoice existing = new Invoice();
        existing.setId("GS41");
        when(this.invoices.findInvoiceForPeriod(eq(this.tenant), any())).thenReturn(Mono.just(existing));

        assertThat(org.junit.jupiter.api.Assertions.assertThrows(graal.systems.core.InternalException.class,
                () -> this.manager.createInvoice(this.tenant, Optional.of(YearMonth.of(2026, 9))).block()).getError().getCode())
                .isEqualTo("INVOICE_ALREADY_EXISTS");
        verify(this.identifiers, never()).nextInvoiceNumber(any());
    }

    @Test
    @DisplayName("une facture sans document se télécharge : son PDF est rendu depuis ses lignes, puis gardé")
    void aStoredInvoiceWithoutDocumentIsRenderedOnDownload() throws Exception {
        RbacService rbac = mock(RbacService.class);
        when(rbac.doIfPermission(any(), any(String.class), any(String.class), any(String.class), org.mockito.ArgumentMatchers.<Mono<Object>>any())).thenAnswer(a -> a.getArgument(4));
        InvoiceManager reader = new InvoiceManager(rbac, this.invoices, () -> this.now, this.usages, this.prices, this.subscriptions,
                this.paymentMethods, this.identifiers, this.messages, new InvoicePdfRenderer(), this.properties, NO_TRANSACTION,
                this.transactions, new InvoiceSigner(), TestSigning.keys(this.properties));
        Invoice stored = new Invoice();
        stored.setId("GS7");
        stored.setCreated(this.now);
        stored.setSubTotal(eur("10.00"));
        stored.setTaxesTotal(eur("2.00"));
        stored.setTotal(eur("12.00"));
        InvoiceItem item = new InvoiceItem();
        item.setProductType(ProductType.EGRESS);
        item.setProductReference("internet");
        item.setQuantity(BigDecimal.TEN);
        item.setPrice(eur("1.00"));
        item.setTotal(eur("10.00"));
        when(this.invoices.downloadInvoiceById(this.tenant, "GS7")).thenReturn(Mono.just(new BytesBlob(null, null)));
        when(this.invoices.findInvoiceById(this.tenant, "GS7")).thenReturn(Mono.just(stored));
        when(this.invoices.findInvoiceItems(this.tenant, stored)).thenReturn(Flux.just(item));

        Blob blob = reader.downloadInvoiceById(this.tenant, "GS7").block();

        assertThat(blob).isNotNull();
        assertThat(text(((BytesBlob) blob).getData())).contains("N° GS7").contains("12,00 EUR");
        verify(this.invoices).uploadInvoice(this.tenant, stored, blob);
    }

    static String text(byte[] pdf) throws Exception {
        assertThat(new String(pdf, 0, 5, java.nio.charset.StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        try (PDDocument document = Loader.loadPDF(pdf)) {
            return new PDFTextStripper().getText(document);
        }
    }

    @Test
    @DisplayName("les montants s'impriment au format français, sans espace fine que la police n'a pas")
    void amountsAreFrench() {
        assertThat(InvoicePdfRenderer.amount(eur("1440"))).isEqualTo("1 440,00 EUR");
        assertThat(InvoicePdfRenderer.amount(eur("0.005"))).isEqualTo("0,01 EUR");
        assertThat(InvoicePdfRenderer.number(new BigDecimal("1234567.891"), 2)).isEqualTo("1 234 567,89");
    }

    // ── Factur-X, signature, avoir (L01 vague 2, ADR 0038) ──────────────────────────────────────────

    private byte[] issueSeptember() {
        this.manager.createInvoice(this.tenant, Optional.of(YearMonth.of(2026, 9))).block();
        ArgumentCaptor<Blob> blob = ArgumentCaptor.forClass(Blob.class);
        verify(this.invoices).uploadInvoice(eq(this.tenant), any(), blob.capture());
        return ((BytesBlob) blob.getValue()).getData();
    }

    /** Le validateur Factur-X de Mustang (veraPDF pour PDF/A-3, XSD et Schematron EN 16931 pour le XML). */
    static void assertFacturX(byte[] pdf, String name) {
        org.mustangproject.validator.ZUGFeRDValidator validator = new org.mustangproject.validator.ZUGFeRDValidator();
        String report = validator.validate(pdf, name);
        try {
            // La preuve, gardée à côté des rapports de surefire.
            java.nio.file.Files.createDirectories(java.nio.file.Path.of("target", "facturx"));
            java.nio.file.Files.writeString(java.nio.file.Path.of("target", "facturx", name + ".report.xml"), report);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        assertThat(validator.wasCompletelyValid()).as("rapport du validateur Factur-X :\n" + report).isTrue();
        assertThat(report).contains("EN16931").contains("isCompliant=true").contains("flavour=3b");
        assertThat(report).as("règles françaises de la facturation électronique (BR-FR)").doesNotContain("BR-FR");
    }

    @Test
    @DisplayName("la facture est un PDF/A-3 Factur-X EN 16931 VALIDE (validateur Mustang), signée PAdES B-B")
    void theInvoiceIsAValidSignedFacturX() throws Exception {
        byte[] pdf = issueSeptember();

        assertFacturX(pdf, "invoice-GS-2026-0042.pdf");
        try (PDDocument document = Loader.loadPDF(pdf)) {
            var names = document.getDocumentCatalog().getNames().getEmbeddedFiles().getNames();
            assertThat(names).containsKey("factur-x.xml");
            String xml = new String(names.get("factur-x.xml").getEmbeddedFile().toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
            assertThat(xml).contains("<ram:TypeCode>380</ram:TypeCode>").contains("<ram:ID>GS-2026-0042</ram:ID>")
                    .contains("<ram:GrandTotalAmount>145.44</ram:GrandTotalAmount>").contains("FR7630006000011234567890189");

            var signatures = document.getSignatureDictionaries();
            assertThat(signatures).hasSize(1);
            var signature = signatures.get(0);
            assertThat(signature.getSubFilter()).isEqualTo("ETSI.CAdES.detached");
            int[] range = signature.getByteRange();
            assertThat(range[0]).isZero();
            assertThat((long) range[2] + range[3]).as("la signature couvre tout le fichier").isEqualTo(pdf.length);
            org.bouncycastle.cms.CMSSignedData cms = new org.bouncycastle.cms.CMSSignedData(
                    new org.bouncycastle.cms.CMSProcessableByteArray(signature.getSignedContent(pdf)), new java.io.ByteArrayInputStream(signature.getContents(pdf)));
            org.bouncycastle.cms.SignerInformation signer = cms.getSignerInfos().getSigners().iterator().next();
            var holder = (org.bouncycastle.cert.X509CertificateHolder) cms.getCertificates().getMatches(signer.getSID()).iterator().next();
            assertThat(signer.verify(new org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoVerifierBuilder().build(holder))).isTrue();
            assertThat(signer.getSignedAttributes().get(org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers.id_aa_signingCertificateV2)).isNotNull();
            assertThat(signer.getSignedAttributes().get(org.bouncycastle.asn1.cms.CMSAttributes.signingTime)).as("PAdES : pas de signing-time").isNull();
            assertThat(holder.getSubject().toString()).contains("Opérateur graal SAS");
        }
        // Le contenu signé est intact : modifier un octet du PDF casse la signature.
        byte[] tampered = pdf.clone();
        tampered[100] ^= 1;
        try (PDDocument document = Loader.loadPDF(pdf)) {
            var signature = document.getSignatureDictionaries().get(0);
            org.bouncycastle.cms.CMSSignedData cms = new org.bouncycastle.cms.CMSSignedData(
                    new org.bouncycastle.cms.CMSProcessableByteArray(signature.getSignedContent(tampered)), new java.io.ByteArrayInputStream(signature.getContents(pdf)));
            org.bouncycastle.cms.SignerInformation signer = cms.getSignerInfos().getSigners().iterator().next();
            var holder = (org.bouncycastle.cert.X509CertificateHolder) cms.getCertificates().getMatches(signer.getSID()).iterator().next();
            org.junit.jupiter.api.Assertions.assertThrows(org.bouncycastle.cms.CMSException.class,
                    () -> signer.verify(new org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoVerifierBuilder().build(holder)));
        }
    }

    @Test
    @DisplayName("la clé générée est scellée et réutilisée : deux factures, une seule clé, un seul scellement")
    void theGeneratedKeyIsSealedOnceAndReused() {
        InvoiceSigningKeys keys = TestSigning.keys(this.properties);
        int before = TestSigning.SEALS.get();
        var first = keys.current().block();
        var second = keys.current().block();
        assertThat(second).isSameAs(first);
        assertThat(TestSigning.SEALS.get() - before).isEqualTo(1);
        assertThat(first.certificate().getSubjectX500Principal().getName()).contains("Opérateur graal SAS");
    }

    @Test
    @DisplayName("annuler une facture : avoir GS-2026-0043 dans la même séquence (la facture d'avant D7 garde GS42), montants négatifs, PDF « AVOIR », Factur-X 381 valide")
    void aCancelledInvoiceGetsANumberedCreditNote() throws Exception {
        Invoice original = new Invoice();
        original.setId("GS42");
        original.setStatus("UNPAID");
        original.setCreated(Instant.parse("2026-10-01T08:00:00Z"));
        original.setStartPeriod(Instant.parse("2026-09-01T00:00:00Z"));
        original.setEndPeriod(Instant.parse("2026-09-30T23:59:59.999Z"));
        original.setSubTotal(eur("121.20"));
        original.setTaxesTotal(eur("24.24"));
        original.setTotal(eur("145.44"));
        InvoiceItem item = new InvoiceItem();
        item.setProductType(ProductType.EGRESS);
        item.setProductReference("internet");
        item.setQuantity(new BigDecimal("1010"));
        item.setPrice(eur("0.12"));
        item.setTotal(eur("121.20"));
        when(this.invoices.findInvoiceById(this.tenant, "GS42")).thenReturn(Mono.just(original));
        when(this.invoices.findInvoiceItems(this.tenant, original)).thenReturn(Flux.just(item));
        when(this.invoices.updateInvoice(eq(this.tenant), any())).thenAnswer(a -> Mono.just(a.getArgument(1)));
        // doAnswer : un second when(…) appellerait le mock (argument nul) et déclencherait la réponse du @BeforeEach.
        org.mockito.Mockito.doAnswer(a -> Mono.just(InvoiceNumber.of(2026, 43, a.<Supplier<Instant>>getArgument(0).get())))
                .when(this.identifiers).nextInvoiceNumber(any());
        when(this.transactions.cancelOpenTransactions(eq(this.tenant), eq("GS42"), any())).thenReturn(Mono.just(1L));

        Invoice credit = this.manager.cancelInvoice(this.tenant, "GS42").block();

        assertThat(credit.getId()).isEqualTo("GS-2026-0043");
        assertThat(credit.isCreditNote()).isTrue();
        assertThat(credit.getCreditedInvoiceId()).isEqualTo("GS42");
        assertThat(credit.getStatus()).isEqualTo("ISSUED");
        assertThat(credit.getTotal().getNumber().numberValue(BigDecimal.class)).isEqualByComparingTo("-145.44");
        assertThat(original.getStatus()).isEqualTo("CANCELLED");
        assertThat(original.getCreditNoteId()).isEqualTo("GS-2026-0043");
        verify(this.invoices).updateInvoice(this.tenant, original);
        verify(this.transactions).cancelOpenTransactions(eq(this.tenant), eq("GS42"), any());
        ArgumentCaptor<Blob> blob = ArgumentCaptor.forClass(Blob.class);
        verify(this.invoices).uploadInvoice(eq(this.tenant), eq(credit), blob.capture());
        byte[] pdf = ((BytesBlob) blob.getValue()).getData();
        assertThat(blob.getValue().getMetadata().getFilename()).isEqualTo("credit-note-GS-2026-0043.pdf");
        assertThat(text(pdf)).contains("AVOIR").contains("N° GS-2026-0043").contains("Annule la facture GS42").contains("-145,44 EUR");
        assertFacturX(pdf, "credit-note-GS-2026-0043.pdf");
        try (PDDocument document = Loader.loadPDF(pdf)) {
            String xml = new String(document.getDocumentCatalog().getNames().getEmbeddedFiles().getNames().get("factur-x.xml")
                    .getEmbeddedFile().toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
            assertThat(xml).contains("<ram:TypeCode>381</ram:TypeCode>").contains("<ram:IssuerAssignedID>GS42</ram:IssuerAssignedID>")
                    .contains("<ram:GrandTotalAmount>145.44</ram:GrandTotalAmount>");
        }
    }

    @Test
    @DisplayName("une facture émise ne se supprime plus : 400 INVOICE_ISSUED ; un avoir ne s'annule pas")
    void anIssuedInvoiceIsNeverDeleted() {
        Invoice issued = new Invoice();
        issued.setId("GS42");
        issued.setStatus("UNPAID");
        when(this.invoices.findInvoiceById(this.tenant, "GS42")).thenReturn(Mono.just(issued));
        var deleted = org.junit.jupiter.api.Assertions.assertThrows(graal.systems.core.InternalException.class,
                () -> this.manager.deleteInvoiceByInvoiceId(this.tenant, "GS42").block());
        assertThat(deleted.getError().getCode()).isEqualTo("INVOICE_ISSUED");
        verify(this.invoices, never()).deleteInvoice(any(), any());

        Invoice credit = new Invoice();
        credit.setId("GS44");
        credit.setKind(Invoice.CREDIT_NOTE);
        when(this.invoices.findInvoiceById(this.tenant, "GS44")).thenReturn(Mono.just(credit));
        var refused = org.junit.jupiter.api.Assertions.assertThrows(graal.systems.core.InternalException.class,
                () -> this.manager.cancelInvoice(this.tenant, "GS44").block());
        assertThat(refused.getError().getCode()).isEqualTo("INVOICE_NOT_PAYABLE");
    }

    @Test
    @DisplayName("émission automatique (ADR 0089) : même facture que POST /invoices quand il y a quelque chose à facturer")
    void theMonthlyIssueIsTheSameInvoice() {
        Invoice invoice = this.manager.issueMonthlyInvoice(this.tenant, YearMonth.of(2026, 9)).block();
        assertThat(invoice).isNotNull();
        assertThat(invoice.getId()).isEqualTo("GS-2026-0042");
        assertThat(invoice.getTotal().getNumber().numberValueExact(BigDecimal.class)).isEqualByComparingTo("145.44");
        verify(this.invoices).createInvoice(eq(this.tenant), any());
    }

    @Test
    @DisplayName("rien à facturer : l'émission automatique ne rend RIEN et ne tire aucun numéro ; POST /invoices émet une facture à 0 € (inchangé)")
    void nothingToInvoice() {
        // Aucun usage du mois.
        when(this.usages.getUsageFor(eq(this.tenant), anyMap(), any(), any())).thenReturn(Mono.just(List.of()));
        assertThat(this.manager.issueMonthlyInvoice(this.tenant, YearMonth.of(2026, 9)).blockOptional()).isEmpty();
        // De l'usage, mais aucun prix pour ce qui a été consommé.
        when(this.usages.getUsageFor(eq(this.tenant), anyMap(), any(), any())).thenReturn(Mono.just(List.of(
                usage(ProductType.INSTANCE, "sans-prix", 600))));
        assertThat(this.manager.issueMonthlyInvoice(this.tenant, YearMonth.of(2026, 9)).blockOptional()).isEmpty();
        verify(this.identifiers, never()).nextInvoiceNumber(any());
        verify(this.invoices, never()).createInvoice(any(), any());

        // Le geste explicite de l'administrateur, lui, émet toujours (comportement de L01, documenté par ADR 0089).
        Invoice zero = this.manager.createInvoice(this.tenant, Optional.of(YearMonth.of(2026, 9))).block();
        assertThat(zero).isNotNull();
        assertThat(zero.getTotal().isZero()).isTrue();
        verify(this.identifiers).nextInvoiceNumber(any());
    }
}
