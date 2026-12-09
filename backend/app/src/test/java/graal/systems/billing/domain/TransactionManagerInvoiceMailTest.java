package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import graal.systems.billing.Invoice;
import graal.systems.billing.Subscription;
import graal.systems.billing.Transaction;
import graal.systems.billing.adapter.InvoiceRepositoryAdapter;
import graal.systems.billing.adapter.LocalPaymentMethodRepositoryAdapter;
import graal.systems.billing.adapter.LocalTransactionRepositoryAdapter;
import graal.systems.billing.adapter.MessageSenderAdapter;
import graal.systems.billing.adapter.SubscriptionRepositoryAdapter;
import graal.systems.common.FreemarkerRenderer;
import graal.systems.core.Blob;
import graal.systems.core.Contact;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Dette 27 (2026-10-06) : l'echec du courriel de facture etait journalise en WARN, sans le numero
 * de la facture — le gabarit manquant est ainsi passe inapercu. Le paiement, lui, doit rester
 * enregistre : l'erreur est rattrapee (le prestataire de paiement rejouerait sinon sa notification),
 * mais en ERROR et en nommant la facture.
 */
class TransactionManagerInvoiceMailTest {

    private final LocalTransactionRepositoryAdapter transactions = mock(LocalTransactionRepositoryAdapter.class);
    private final MessageSenderAdapter messages = mock(MessageSenderAdapter.class);
    private final InvoiceRepositoryAdapter invoices = mock(InvoiceRepositoryAdapter.class);
    private final SubscriptionRepositoryAdapter subscriptions = mock(SubscriptionRepositoryAdapter.class);
    private final Instant now = Instant.parse("2026-10-06T08:00:00Z");

    private final TransactionManager manager = new TransactionManager(mock(RbacService.class),
            PaymentProviders.of(), this.transactions, this.messages, this.invoices,
            this.subscriptions, mock(LocalPaymentMethodRepositoryAdapter.class), () -> this.now);

    private final Tenant tenant = new Tenant();
    private final Invoice invoice = new Invoice();
    private final Blob pdf = new graal.systems.core.BytesBlob(pdfMetadata(), "%PDF-1.7".getBytes(java.nio.charset.StandardCharsets.UTF_8));

    private Logger logger;
    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void before() {
        this.tenant.setId("energie-demo");
        this.tenant.setName("Energie");
        this.invoice.setId("INV-2026-0042");
        this.invoice.setStatus("UNPAID");
        Transaction transaction = new Transaction();
        transaction.setInvoiceId("INV-2026-0042");
        Subscription subscription = new Subscription();
        Contact contact = new Contact();
        contact.setEmail("claire@energie.test");
        subscription.setContact(contact);

        when(this.transactions.updateTransactionStatusByRemoteTransactionId(this.tenant, "pi_1", "succeeded", this.now))
                .thenReturn(Mono.just(transaction));
        when(this.subscriptions.findSubscriptions(this.tenant)).thenReturn(Flux.just(subscription));
        when(this.invoices.findInvoiceById(this.tenant, "INV-2026-0042")).thenReturn(Mono.just(this.invoice));
        when(this.invoices.downloadInvoiceById(this.tenant, "INV-2026-0042")).thenReturn(Mono.just(this.pdf));
        when(this.invoices.updateInvoice(eq(this.tenant), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));

        this.logger = (Logger) LoggerFactory.getLogger(TransactionManager.class);
        this.logs = new ListAppender<>();
        this.logs.start();
        this.logger.addAppender(this.logs);
    }

    @AfterEach
    void after() {
        this.logger.detachAppender(this.logs);
    }

    @Test
    @DisplayName("un gabarit de courriel introuvable : paiement enregistre, ERREUR journalisee avec le numero de facture")
    void aTemplateFailureIsLoggedAsAnErrorNamingTheInvoice() {
        // L'erreur que le vrai moteur rend pour un gabarit absent — le defaut de la dette 27.
        FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());
        when(this.messages.sendInvoiceMail(eq(this.tenant), any(), eq(this.invoice), eq(Optional.of(this.pdf))))
                .thenReturn(Mono.fromCallable(() -> renderer.renderFromTemplateAsString("absent-dette-27.html", Map.of())).then());

        this.manager.updateTransactionStatusByRemoteTransactionId(this.tenant, "pi_1", "succeeded").block();

        assertThat(this.invoice.getStatus()).isEqualTo("PAID");
        assertThat(this.invoice.getUpdated()).isEqualTo(this.now);
        verify(this.invoices).updateInvoice(this.tenant, this.invoice);
        assertThat(this.logs.list)
                .filteredOn(e -> e.getLoggerName().equals(TransactionManager.class.getName()))
                .filteredOn(e -> e.getFormattedMessage().contains("Invoice mail not sent"))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.getLevel()).isEqualTo(Level.ERROR);
                    assertThat(e.getFormattedMessage()).contains("INV-2026-0042").contains("energie-demo");
                    assertThat(e.getThrowableProxy()).as("la cause est journalisee").isNotNull();
                });
    }

    @Test
    @DisplayName("un courriel parti : aucune erreur journalisee")
    void aSentMailLogsNoError() {
        when(this.messages.sendInvoiceMail(eq(this.tenant), any(), eq(this.invoice), eq(Optional.of(this.pdf)))).thenReturn(Mono.empty());

        this.manager.updateTransactionStatusByRemoteTransactionId(this.tenant, "pi_1", "succeeded").block();

        assertThat(this.invoice.getStatus()).isEqualTo("PAID");
        assertThat(this.logs.list).noneMatch(e -> e.getLevel() == Level.ERROR);
    }

    /**
     * Ce que l'adaptateur R2DBC rend pour une facture sans document (génération PDF coupée, R3.1) :
     * un blob sans métadonnées ni octets. Le courriel part sans pièce jointe, aucune erreur.
     */
    @Test
    @DisplayName("une facture sans document : courriel envoyé SANS pièce jointe, aucune erreur")
    void anInvoiceWithoutDocumentIsMailedWithoutAttachment() {
        when(this.invoices.downloadInvoiceById(this.tenant, "INV-2026-0042"))
                .thenReturn(Mono.just(new graal.systems.core.BytesBlob(null, null)));
        when(this.messages.sendInvoiceMail(eq(this.tenant), any(), eq(this.invoice), eq(Optional.empty()))).thenReturn(Mono.empty());

        this.manager.updateTransactionStatusByRemoteTransactionId(this.tenant, "pi_1", "succeeded").block();

        assertThat(this.invoice.getStatus()).isEqualTo("PAID");
        verify(this.messages).sendInvoiceMail(eq(this.tenant), any(), eq(this.invoice), eq(Optional.empty()));
        assertThat(this.logs.list).noneMatch(e -> e.getLevel() == Level.ERROR);
    }

    @Test
    @DisplayName("document() : un blob sans métadonnées ou sans octets n'est pas un document")
    void documentRecognisesOnlyARealDocument() {
        assertThat(TransactionManager.document(null)).isEmpty();
        assertThat(TransactionManager.document(new graal.systems.core.BytesBlob(null, null))).isEmpty();
        assertThat(TransactionManager.document(new graal.systems.core.BytesBlob(pdfMetadata(), null))).isEmpty();
        assertThat(TransactionManager.document(this.pdf)).containsSame(this.pdf);
    }

    private static graal.systems.core.BlobMetadata pdfMetadata() {
        graal.systems.core.BlobMetadata metadata = new graal.systems.core.BlobMetadata();
        metadata.setFilename("INV-2026-0042.pdf");
        return metadata;
    }
}
