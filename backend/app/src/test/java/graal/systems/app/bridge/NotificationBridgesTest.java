package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.Invoice;
import graal.systems.billing.Subscription;
import graal.systems.common.FreemarkerRenderer;
import graal.systems.common.SharedPublicUrlsProperties;
import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.ByteBufferBlob;
import graal.systems.core.Company;
import graal.systems.core.Contact;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.PaymentMethod;
import graal.systems.core.SharedConstants;
import graal.systems.core.Tenant;
import graal.systems.core.TrialDetails;
import graal.systems.core.json.SharedJacksonConfigurer;
import graal.systems.notification.Message;
import graal.systems.notification.Notification;
import graal.systems.notification.domain.MessageManager;
import graal.systems.notification.mail.SimpleMailMessageChannelAdapterImpl;
import graal.systems.notification.port.MessageManagerInputPort;
import graal.systems.notification.port.NotificationManagerInputPort;
import graal.systems.notification.port.TenantManagerInputPort;
import graal.systems.support.SubscriptionDetails;
import graal.systems.support.Ticket;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.util.MimeTypeUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.Map;
import java.util.Optional;

import static graal.systems.app.bridge.IamBridgesTest.assertNamedError;
import static graal.systems.app.bridge.InternalCallTest.currentAuthentication;
import static graal.systems.app.bridge.InternalCallTest.tenant;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Les ponts notification : un test par pont (trois beans), et ce que la frontiere HTTP imposait —
 * l'emetteur plateforme que {@code MessageManager} exige, le locataire relu, et les variables de
 * gabarit qui traversaient le JSON.
 */
class NotificationBridgesTest {

    private final TenantManagerInputPort tenants = mock(TenantManagerInputPort.class);
    private final MessageManagerInputPort messages = mock(MessageManagerInputPort.class);
    private final NotificationManagerInputPort notifications = mock(NotificationManagerInputPort.class);

    /** Le mapper de l'application : memes mixins que ceux que le JSON de la requete traversait. */
    private final JsonMapper objectMapper = mapper();

    private final NotificationBridges bridges = new NotificationBridges(new InternalCall("", "graal-internal", "platform-admin"),
            this.tenants, this.messages, this.notifications, this.objectMapper);

    private final Tenant tenant = tenant("energie-demo");
    private final Tenant notificationTenant = tenant("energie-demo");
    private final Tenant adminTenant = tenant(SharedConstants.ADMIN_TENANT);
    private final List<Authentication> seen = new ArrayList<>();

    private static JsonMapper mapper() {
        JsonMapper.Builder builder = JsonMapper.builder();
        SharedJacksonConfigurer.configure(builder);
        return builder.build();
    }

    @BeforeEach
    void before() {
        when(this.tenants.findTenantById("energie-demo")).thenReturn(Mono.just(this.notificationTenant).hide());
        when(this.tenants.findTenantById(SharedConstants.ADMIN_TENANT)).thenReturn(Mono.just(this.adminTenant).hide());
        when(this.tenants.findTenantById("inconnu")).thenReturn(Mono.<Tenant>empty().hide());
        when(this.messages.sendMessage(any(), any(), any())).thenAnswer(i -> observed(i.getArgument(1)));
        when(this.notifications.sendNotification(any(), any())).thenAnswer(i -> observed(null).then());
    }

    private <T> Mono<T> observed(T value) {
        return currentAuthentication().doOnNext(this.seen::add).flatMap(a -> Mono.justOrEmpty(value));
    }

    /**
     * Le pont est APPELE depuis un fil non bloquant de Reactor, pas seulement souscrit : un
     * {@code block()} a l'assemblage leverait aussi {@code IllegalStateException}.
     */
    private static void call(Supplier<Mono<?>> mono) {
        Mono.defer(mono).subscribeOn(Schedulers.parallel()).block();
    }

    @Test
    @DisplayName("billing : MessageSenderAdapter, courriel de facturation et facture jointe")
    void billingMessageSenderBridge() {
        var bridge = this.bridges.billingMessageSenderBridge();
        Subscription subscription = new Subscription();
        subscription.setContact(contact());
        Company company = new Company();
        company.setName("Energie SA");
        company.setVatId("FR00");
        subscription.setCompany(company);
        Invoice invoice = new Invoice();
        invoice.setId("inv-1");

        call(() -> bridge.sendBillingNotificationMail(this.tenant, subscription, invoice, new PaymentMethod()));

        Message sent = sentMessage(this.notificationTenant, Optional.empty());
        assertThat(sent.getBody()).isEqualTo("template:billing-notification");
        assertThat(sent.getSubject()).isEqualTo("Billing Statement Available [Account: energie-demo]");
        assertThat(sent.getFrom()).isEqualTo("no-reply@graal.systems");
        assertThat(sent.getTo()).isEqualTo("mail:claire@energie.test");
        // Par HTTP, vars traversait le JSON : le gabarit lit des cartes aux cles du contrat, pas
        // des beans Java. « paymentmethod » porte la societe, comme l'adaptateur Feign l'envoyait.
        assertThat(sent.getVars().get("contact")).isInstanceOf(Map.class);
        assertThat((Map<String, Object>) sent.getVars().get("contact")).containsEntry("first_name", "Claire");
        assertThat((Map<String, Object>) sent.getVars().get("paymentmethod")).containsEntry("name", "Energie SA");
        assertThat(sent.getVars()).containsEntry("tenant_id", "energie-demo");

        ByteBufferBlob pdf = new ByteBufferBlob();
        BlobMetadata metadata = new BlobMetadata();
        metadata.setFilename("facture.pdf");
        metadata.setContentType(MimeTypeUtils.parseMimeType("application/pdf"));
        pdf.setMetadata(metadata);
        byte[] bytes = "%PDF-1.7 facture".getBytes(StandardCharsets.UTF_8);
        pdf.setData(Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(bytes)));

        call(() -> bridge.sendInvoiceMail(this.tenant, subscription, invoice, Optional.of(pdf)));

        ArgumentCaptor<Optional<Blob>> attachment = ArgumentCaptor.forClass(Optional.class);
        ArgumentCaptor<Message> message = ArgumentCaptor.forClass(Message.class);
        verify(this.messages, times(2)).sendMessage(eq(this.notificationTenant), message.capture(), attachment.capture());
        assertThat(message.getValue().getBody()).isEqualTo("template:invoice");
        assertThat(message.getValue().getVars()).doesNotContainKey("paymentmethod");
        Blob joined = attachment.getValue().orElseThrow();
        assertThat(joined.getMetadata().getFilename()).isEqualTo("facture.pdf");
        assertThat(joined.getMetadata().getContentType().toString()).isEqualTo("application/pdf");
        assertThat(joined.getMetadata().getSize()).isEqualTo(bytes.length);
        assertThat(joined.toBytes().block()).isEqualTo(bytes);

        assertOnlyThePlatformIssuerWasSeen(2, "energie-demo");
    }

    @Test
    @DisplayName("support : MessageSenderAdapter, accueil et message aux equipes internes")
    void supportMessageSenderBridge() {
        var bridge = this.bridges.supportMessageSenderBridge();

        call(() -> bridge.sendWelcomeMail(this.tenant, "Claire", "claire@energie.test"));
        Message welcome = sentMessage(this.notificationTenant, Optional.empty());
        assertThat(welcome.getBody()).isEqualTo("template:welcome");
        assertThat(welcome.getSubject()).isEqualTo("Welcome on GraalSystems!");
        assertThat(welcome.getTo()).isEqualTo("mail:claire@energie.test");
        assertThat(welcome.getVars()).containsEntry("tenant", "energie-demo").containsEntry("firstname", "Claire");

        Ticket ticket = subscriptionTicket("0600000000");
        call(() -> bridge.sendBusinessNotificationMessage(ticket));

        ArgumentCaptor<Message> message = ArgumentCaptor.forClass(Message.class);
        verify(this.messages).sendMessage(eq(this.adminTenant), message.capture(), eq(Optional.empty()));
        assertThat(message.getValue().getTo()).isEqualTo("teams:internal");
        assertThat(message.getValue().getBody()).isEqualTo("template:tenant_new");
        assertThat(message.getValue().getVars())
                .containsEntry("company", "Not defined")
                .containsEntry("payment_method", "Trial")
                .containsEntry("ticket_id", "ticket-1");
        assertOnlyThePlatformIssuerWasSeen(1, "energie-demo");
        assertThat(((InternalAuthentication) this.seen.get(1)).getTenantId()).isEqualTo(SharedConstants.ADMIN_TENANT);
    }

    @Test
    @DisplayName("support : un ticket qui n'est pas une inscription n'envoie rien ; un champ nul rend une erreur, pas une exception")
    void supportBusinessNotificationEdges() {
        var bridge = this.bridges.supportMessageSenderBridge();
        Ticket other = new Ticket();
        other.setId("t2");
        call(() -> bridge.sendBusinessNotificationMessage(other));
        verify(this.messages, never()).sendMessage(any(), any(), any());

        // Map.of refuse une valeur nulle : dans le Mono.fromCallable d'origine c'etait un signal
        // d'erreur, que TicketManager rattrape et journalise. Le pont ne doit pas lever a l'assemblage.
        Mono<Void> withoutPhone = bridge.sendBusinessNotificationMessage(subscriptionTicket(null));
        assertThatThrownBy(() -> call(() -> withoutPhone)).isInstanceOf(NullPointerException.class);
    }

    @Test
    @DisplayName("system : NotificationRepositoryAdapter, six notifications de run, erreurs avalees")
    void systemNotificationRepositoryBridge() {
        var bridge = this.bridges.systemNotificationRepositoryBridge();
        Job job = new Job();
        job.setName("prevision");
        JobRun run = new JobRun();
        run.setId("r1");
        Workflow workflow = new Workflow();
        workflow.setName("chaine");
        WorkflowRun workflowRun = new WorkflowRun();
        workflowRun.setId("w1");

        call(() -> bridge.startedJobRun(this.tenant, "claire", job, run));
        call(() -> bridge.completeJobRun(this.tenant, "claire", job, run));
        call(() -> bridge.failedJobRun(this.tenant, "claire", job, run));
        call(() -> bridge.startedWorkflowRun(this.tenant, "claire", workflow, workflowRun));
        call(() -> bridge.completeWorkflowRun(this.tenant, "claire", workflow, workflowRun));
        call(() -> bridge.failedWorkflowRun(this.tenant, "claire", workflow, workflowRun));

        ArgumentCaptor<Notification> notification = ArgumentCaptor.forClass(Notification.class);
        verify(this.notifications, times(6)).sendNotification(eq(this.notificationTenant), notification.capture());
        assertThat(notification.getAllValues()).extracting(Notification::getSubject).containsExactly(
                "Job started!", "Job completed!", "Job failed!",
                "Workflow started!", "Workflow completed!", "Workflow failed!");
        assertThat(notification.getAllValues()).extracting(Notification::getIcon).containsExactly(
                "success", "success", "failed", "success", "success", "failed");
        assertThat(notification.getAllValues().get(0).getBody()).isEqualTo("Run r1 for job prevision has started");
        assertThat(notification.getAllValues().get(5).getBody()).isEqualTo("Run w1 for workflow chaine has failed");
        assertThat(notification.getAllValues()).extracting(Notification::getTo).containsOnly("claire");
        assertOnlyThePlatformIssuerWasSeen(6, "energie-demo");

        // Une notification perdue ne fait jamais echouer le run : locataire inconnu, gestionnaire en erreur.
        call(() -> bridge.startedJobRun(tenant("inconnu"), "claire", job, run));
        when(this.notifications.sendNotification(any(), any())).thenReturn(Mono.error(new IllegalStateException("boite pleine")));
        call(() -> bridge.completeJobRun(this.tenant, "claire", job, run));
    }

    @Test
    @DisplayName("locataire inconnu de notification : TENANT_NOT_FOUND avant le gestionnaire")
    void anUnknownTenantIsRefusedBeforeTheManager() {
        assertNamedError(() -> call(() -> this.bridges.supportMessageSenderBridge()
                .sendWelcomeMail(tenant("inconnu"), "Claire", "claire@energie.test")), "TENANT_NOT_FOUND");
        verify(this.messages, never()).sendMessage(any(), any(), any());
    }

    /**
     * Les autres tests simulent {@code MessageManager} : ils ne voient donc pas ce que le vrai
     * gestionnaire fait de l'envoi. Ici tout est reel jusqu'au transport SMTP — pont,
     * {@code InternalCall}, {@code MessageManager} et son controle d'emetteur, gabarit FreeMarker,
     * {@code SimpleMailMessageChannelAdapterImpl} — et seul {@code doSend} est remplace, pour noter
     * sur quel fil il s'execute. Le pont est appele depuis un fil non bloquant de Reactor, comme
     * depuis la boucle d'evenements ou le fil du pilote R2DBC ({@code POST /tickets}) : l'envoi,
     * bloquant, ne doit pas y rester.
     */
    @Test
    @DisplayName("support : l'accueil, du pont jusqu'au serveur SMTP, n'est jamais envoye sur un fil non bloquant")
    void theWelcomeMailNeverBlocksTheCallerThread() {
        List<String> fils = new ArrayList<>();
        List<Boolean> filsNonBloquants = new ArrayList<>();
        List<String> destinataires = new ArrayList<>();
        JavaMailSenderImpl smtp = new JavaMailSenderImpl() {
            @Override
            protected void doSend(MimeMessage[] mimeMessages, Object[] originalMessages) {
                for (MimeMessage mimeMessage : mimeMessages) {
                    fils.add(Thread.currentThread().getName());
                    filsNonBloquants.add(Schedulers.isInNonBlockingThread());
                    try {
                        destinataires.add(mimeMessage.getAllRecipients()[0].toString());
                    } catch (MessagingException e) {
                        throw new IllegalStateException(e);
                    }
                }
            }
        };
        SharedPublicUrlsProperties urls = new SharedPublicUrlsProperties();
        urls.setConsole("https://console.graal.test");
        urls.setDocumentation("https://docs.graal.test");
        // La vraie règle « administrateur de la plateforme » (AbstractRbacService) : InternalCall porte
        // platform-admin, et c'est ce qui ouvre MessageManager.sendMessage depuis le 2026-10-03.
        MessageManager manager = new MessageManager(new graal.systems.security.rbac.AbstractRbacService() {
            @Override
            public reactor.core.publisher.Mono<Void> assign(graal.systems.core.Tenant t, String r, String pt, String pi, String rt, String ri) {
                return reactor.core.publisher.Mono.empty();
            }

            @Override
            public reactor.core.publisher.Mono<Boolean> hasPermission(graal.systems.core.Tenant t, graal.systems.security.rbac.Scope scope, String pt, String pi) {
                return reactor.core.publisher.Mono.just(false);
            }
        }, List.of(new SimpleMailMessageChannelAdapterImpl(smtp)),
                new FreemarkerRenderer(Optional.of(this.objectMapper)), urls);
        NotificationBridges real = new NotificationBridges(new InternalCall("", "graal-internal", "platform-admin"),
                this.tenants, manager, this.notifications, this.objectMapper);

        call(() -> real.supportMessageSenderBridge().sendWelcomeMail(this.tenant, "Claire", "claire@energie.test"));

        assertThat(destinataires).containsExactly("claire@energie.test");
        assertThat(filsNonBloquants)
                .as("envoi SMTP sur le fil non bloquant %s — il doit partir sur boundedElastic", fils)
                .containsExactly(false);
        assertThat(fils.getFirst()).startsWith("boundedElastic-");
    }

    /**
     * Dette 27 (2026-10-06) : le courriel de facture n'etait jamais parti, faute de gabarit
     * {@code invoice.html}. Tout est reel jusqu'au transport SMTP, comme ci-dessus — pont, mapper de
     * l'application AVEC les mixins de billing (cles {@code start_period}, {@code total.amount}…),
     * {@code MessageManager}, FreeMarker, {@code SimpleMailMessageChannelAdapterImpl} — et le
     * {@code MimeMessage} reellement construit est relu : sujet, corps HTML, piece jointe PDF.
     */
    @Test
    @DisplayName("billing : le courriel de facture est rendu par le vrai gabarit et part avec son PDF")
    void theInvoiceMailIsRenderedAndSentWithItsPdf() throws Exception {
        List<MimeMessage> envoyes = new ArrayList<>();
        JavaMailSenderImpl smtp = new JavaMailSenderImpl() {
            @Override
            protected void doSend(MimeMessage[] mimeMessages, Object[] originalMessages) {
                capture(envoyes, mimeMessages);
            }
        };
        JsonMapper.Builder builder = JsonMapper.builder();
        graal.systems.billing.json.CoreJacksonConfigurer.configure(builder);
        JsonMapper billingMapper = builder.build();
        NotificationBridges real = realBridges(smtp, billingMapper);

        Subscription subscription = new Subscription();
        Contact contact = contact();
        contact.setPassword("ne-doit-pas-sortir");
        subscription.setContact(contact);
        Company company = new Company();
        company.setName("Energie <SA>");
        subscription.setCompany(company);
        Invoice invoice = new Invoice();
        invoice.setId("INV-2026-0042");
        invoice.setStatus("PAID");
        invoice.setStartPeriod(java.time.Instant.parse("2026-09-01T00:00:00Z"));
        invoice.setEndPeriod(java.time.Instant.parse("2026-09-30T23:59:59Z"));
        invoice.setSubTotal(org.javamoney.moneta.Money.of(new java.math.BigDecimal("1200.00"), "EUR"));
        invoice.setTaxesTotal(org.javamoney.moneta.Money.of(new java.math.BigDecimal("240.00"), "EUR"));
        invoice.setTotal(org.javamoney.moneta.Money.of(new java.math.BigDecimal("1440.00"), "EUR"));
        ByteBufferBlob pdf = new ByteBufferBlob();
        BlobMetadata metadata = new BlobMetadata();
        metadata.setFilename("INV-2026-0042.pdf");
        metadata.setContentType(MimeTypeUtils.parseMimeType("application/pdf"));
        pdf.setMetadata(metadata);
        byte[] bytes = "%PDF-1.7 facture INV-2026-0042".getBytes(StandardCharsets.UTF_8);
        pdf.setData(Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(bytes)));

        call(() -> real.billingMessageSenderBridge().sendInvoiceMail(this.tenant, subscription, invoice, Optional.of(pdf)));

        assertThat(envoyes).hasSize(1);
        MimeMessage mail = envoyes.getFirst();
        assertThat(mail.getAllRecipients()[0].toString()).isEqualTo("claire@energie.test");
        assertThat(mail.getSubject()).isEqualTo("Invoice INV-2026-0042 paid [Account: energie-demo]");

        List<jakarta.mail.Part> parts = new ArrayList<>();
        leaves(mail, parts);
        String html = null;
        jakarta.mail.Part joined = null;
        for (jakarta.mail.Part part : parts) {
            if (jakarta.mail.Part.ATTACHMENT.equalsIgnoreCase(part.getDisposition())) {
                joined = part;
            } else if (part.isMimeType("text/html")) {
                html = (String) part.getContent();
            }
        }
        assertThat(html).as("corps HTML du courriel").isNotNull();
        assertThat(html)
                .contains("Hello Claire,")
                .contains("you will find it attached to this e-mail as a PDF")
                .doesNotContain("is not attached")
                .contains("INV-2026-0042")
                .contains("energie-demo")
                .contains("2026-09-01").contains("2026-09-30")
                .contains("1200.00 EUR").contains("240.00 EUR").contains("1440.00 EUR")
                .contains("PAID")
                .contains("href=\"https://console.graal.test\"")
                // L'echappement HTML est automatique : un nom de societe n'injecte aucune balise.
                .contains("Energie &lt;SA&gt;").doesNotContain("Energie <SA>")
                .doesNotContain("ne-doit-pas-sortir")
                .doesNotContain("${");
        assertThat(joined).as("piece jointe PDF").isNotNull();
        assertThat(joined.getFileName()).isEqualTo("INV-2026-0042.pdf");
        assertThat(joined.getContentType()).startsWith("application/pdf");
        assertThat(joined.getInputStream().readAllBytes()).isEqualTo(bytes);
    }

    /**
     * Le gabarit tient sans les champs facultatifs : une facture sans periode ni sous-totaux, un
     * contact sans prenom, une societe sans nom — FreeMarker leve sur toute variable absente.
     */
    @Test
    @DisplayName("billing : le courriel de facture se rend avec les seuls champs obligatoires")
    void theInvoiceMailRendersWithoutOptionalFields() throws Exception {
        List<MimeMessage> envoyes = new ArrayList<>();
        JavaMailSenderImpl smtp = new JavaMailSenderImpl() {
            @Override
            protected void doSend(MimeMessage[] mimeMessages, Object[] originalMessages) {
                capture(envoyes, mimeMessages);
            }
        };
        JsonMapper.Builder builder = JsonMapper.builder();
        graal.systems.billing.json.CoreJacksonConfigurer.configure(builder);
        NotificationBridges real = realBridges(smtp, builder.build());
        Subscription subscription = new Subscription();
        Contact contact = new Contact();
        contact.setEmail("compta@energie.test");
        subscription.setContact(contact);
        subscription.setCompany(new Company());
        Invoice invoice = new Invoice();
        invoice.setId("INV-1");
        ByteBufferBlob pdf = new ByteBufferBlob();
        BlobMetadata metadata = new BlobMetadata();
        metadata.setFilename("INV-1.pdf");
        metadata.setContentType(MimeTypeUtils.parseMimeType("application/pdf"));
        pdf.setMetadata(metadata);
        pdf.setData(Flux.just(DefaultDataBufferFactory.sharedInstance.wrap("%PDF".getBytes(StandardCharsets.UTF_8))));

        call(() -> real.billingMessageSenderBridge().sendInvoiceMail(this.tenant, subscription, invoice, Optional.of(pdf)));

        assertThat(envoyes).hasSize(1);
        List<jakarta.mail.Part> parts = new ArrayList<>();
        leaves(envoyes.getFirst(), parts);
        assertThat(parts).anySatisfy(p -> {
            assertThat(p.isMimeType("text/html")).isTrue();
            assertThat((String) p.getContent()).contains("Hello,").contains("INV-1").doesNotContain("Billing period");
        });
    }

    /**
     * Une facture SANS document — la generation PDF est coupee (R3.1) : le courriel part quand
     * meme, sans piece jointe, et dit que le PDF sera dans la console (dette 27, 2026-10-06 ;
     * avant, il echouait sur le blob vide). Meme chaine reelle que ci-dessus.
     */
    @Test
    @DisplayName("billing : une facture sans document part sans piece jointe et renvoie a la console")
    void theInvoiceMailWithoutDocumentIsSentWithoutAttachment() throws Exception {
        List<MimeMessage> envoyes = new ArrayList<>();
        JavaMailSenderImpl smtp = new JavaMailSenderImpl() {
            @Override
            protected void doSend(MimeMessage[] mimeMessages, Object[] originalMessages) {
                capture(envoyes, mimeMessages);
            }
        };
        JsonMapper.Builder builder = JsonMapper.builder();
        graal.systems.billing.json.CoreJacksonConfigurer.configure(builder);
        NotificationBridges real = realBridges(smtp, builder.build());
        Subscription subscription = new Subscription();
        subscription.setContact(contact());
        Company company = new Company();
        company.setName("Energie SA");
        subscription.setCompany(company);
        Invoice invoice = new Invoice();
        invoice.setId("INV-2026-0043");
        invoice.setStatus("PAID");
        invoice.setTotal(org.javamoney.moneta.Money.of(new java.math.BigDecimal("99.90"), "EUR"));

        call(() -> real.billingMessageSenderBridge().sendInvoiceMail(this.tenant, subscription, invoice, Optional.empty()));

        assertThat(envoyes).hasSize(1);
        MimeMessage mail = envoyes.getFirst();
        assertThat(mail.getSubject()).isEqualTo("Invoice INV-2026-0043 paid [Account: energie-demo]");
        List<jakarta.mail.Part> parts = new ArrayList<>();
        leaves(mail, parts);
        assertThat(parts).noneMatch(p -> {
            try {
                return jakarta.mail.Part.ATTACHMENT.equalsIgnoreCase(p.getDisposition()) || p.getFileName() != null;
            } catch (MessagingException e) {
                throw new IllegalStateException(e);
            }
        });
        assertThat(parts).anySatisfy(p -> {
            assertThat(p.isMimeType("text/html")).isTrue();
            assertThat((String) p.getContent())
                    .contains("INV-2026-0043")
                    .contains("99.90 EUR")
                    .contains("its PDF is not attached to this e-mail: it will be available in the console once generated")
                    .doesNotContain("you will find it attached")
                    .contains("href=\"https://console.graal.test\"");
        });
    }

    /** Pont reel sur un {@code MessageManager} reel, jusqu'au {@code JavaMailSender} donne. */
    private NotificationBridges realBridges(JavaMailSenderImpl smtp, JsonMapper mapper) {
        SharedPublicUrlsProperties urls = new SharedPublicUrlsProperties();
        urls.setConsole("https://console.graal.test");
        urls.setDocumentation("https://docs.graal.test");
        MessageManager manager = new MessageManager(new graal.systems.security.rbac.AbstractRbacService() {
            @Override
            public reactor.core.publisher.Mono<Void> assign(graal.systems.core.Tenant t, String r, String pt, String pi, String rt, String ri) {
                return reactor.core.publisher.Mono.empty();
            }

            @Override
            public reactor.core.publisher.Mono<Boolean> hasPermission(graal.systems.core.Tenant t, graal.systems.security.rbac.Scope scope, String pt, String pi) {
                return reactor.core.publisher.Mono.just(false);
            }
        }, List.of(new SimpleMailMessageChannelAdapterImpl(smtp)), new FreemarkerRenderer(Optional.of(mapper)), urls);
        return new NotificationBridges(new InternalCall("", "graal-internal", "platform-admin"),
                this.tenants, manager, this.notifications, mapper);
    }

    /**
     * Ce que {@code JavaMailSenderImpl.doSend} ferait avant le transport : {@code saveChanges}
     * calcule les en-tetes ({@code Content-Type} des parties compris), sans quoi le message relu
     * n'a pas encore de type.
     */
    private static void capture(List<MimeMessage> envoyes, MimeMessage[] mimeMessages) {
        for (MimeMessage mimeMessage : mimeMessages) {
            try {
                mimeMessage.saveChanges();
            } catch (MessagingException e) {
                throw new IllegalStateException(e);
            }
            envoyes.add(mimeMessage);
        }
    }

    /** Les feuilles d'un message MIME (corps et pieces jointes), dans l'ordre. */
    private static void leaves(jakarta.mail.Part part, List<jakarta.mail.Part> out) throws Exception {
        if (part.isMimeType("multipart/*")) {
            jakarta.mail.Multipart multipart = (jakarta.mail.Multipart) part.getContent();
            for (int i = 0; i < multipart.getCount(); i++) {
                leaves(multipart.getBodyPart(i), out);
            }
        } else {
            out.add(part);
        }
    }

    private Message sentMessage(Tenant expectedTenant, Optional<Blob> expectedAttachment) {
        ArgumentCaptor<Message> message = ArgumentCaptor.forClass(Message.class);
        verify(this.messages).sendMessage(eq(expectedTenant), message.capture(), eq(expectedAttachment));
        return message.getValue();
    }

    /**
     * {@code MessageManager.sendMessage} refuse tout emetteur qui n'est pas le realm plateforme : le
     * pont doit lui presenter celui du jeton interne, pas l'utilisateur qui a declenche l'envoi.
     */
    private void assertOnlyThePlatformIssuerWasSeen(int atLeast, String tenantId) {
        assertThat(this.seen).hasSizeGreaterThanOrEqualTo(atLeast);
        assertThat(this.seen).allSatisfy(a ->
                assertThat(((Jwt) a.getPrincipal()).getIssuer().toString()).endsWith(SharedConstants.ADMIN_REALM_FULL));
        assertThat(((InternalAuthentication) this.seen.get(0)).getTenantId()).isEqualTo(tenantId);
    }

    private static Contact contact() {
        Contact contact = new Contact();
        contact.setFirstName("Claire");
        contact.setLastName("Martin");
        contact.setEmail("claire@energie.test");
        return contact;
    }

    private static Ticket subscriptionTicket(String phone) {
        SubscriptionDetails details = new SubscriptionDetails();
        Contact contact = contact();
        contact.setPhone(phone);
        details.setContact(contact);
        PaymentMethod paymentMethod = new PaymentMethod();
        paymentMethod.setDetails(new TrialDetails());
        details.setPaymentMethod(paymentMethod);
        Ticket ticket = new Ticket();
        ticket.setId("ticket-1");
        ticket.setDetails(details);
        return ticket;
    }
}
