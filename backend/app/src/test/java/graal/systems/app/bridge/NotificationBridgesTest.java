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
 * The notification bridges: one test per bridge (three beans), and what the HTTP boundary imposed —
 * the platform issuer that {@code MessageManager} requires, the tenant reread, and the template
 * variables that went through JSON.
 */
class NotificationBridgesTest {

    private final TenantManagerInputPort tenants = mock(TenantManagerInputPort.class);
    private final MessageManagerInputPort messages = mock(MessageManagerInputPort.class);
    private final NotificationManagerInputPort notifications = mock(NotificationManagerInputPort.class);

    /** The application mapper: same mixins as those the request JSON went through. */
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
        when(this.tenants.findTenantById("unknown")).thenReturn(Mono.<Tenant>empty().hide());
        when(this.messages.sendMessage(any(), any(), any())).thenAnswer(i -> observed(i.getArgument(1)));
        when(this.notifications.sendNotification(any(), any())).thenAnswer(i -> observed(null).then());
    }

    private <T> Mono<T> observed(T value) {
        return currentAuthentication().doOnNext(this.seen::add).flatMap(a -> Mono.justOrEmpty(value));
    }

    /**
     * The bridge is CALLED from a non-blocking Reactor thread, not only subscribed: a
     * {@code block()} at assembly would also throw {@code IllegalStateException}.
     */
    private static void call(Supplier<Mono<?>> mono) {
        Mono.defer(mono).subscribeOn(Schedulers.parallel()).block();
    }

    @Test
    @DisplayName("billing: MessageSenderAdapter, billing email and attached invoice")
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
        // Over HTTP, vars went through JSON: the template reads maps keyed by the contract keys, not
        // Java beans. "paymentmethod" carries the company, as the Feign adapter sent it.
        assertThat(sent.getVars().get("contact")).isInstanceOf(Map.class);
        assertThat((Map<String, Object>) sent.getVars().get("contact")).containsEntry("first_name", "Claire");
        assertThat((Map<String, Object>) sent.getVars().get("paymentmethod")).containsEntry("name", "Energie SA");
        assertThat(sent.getVars()).containsEntry("tenant_id", "energie-demo");

        ByteBufferBlob pdf = new ByteBufferBlob();
        BlobMetadata metadata = new BlobMetadata();
        metadata.setFilename("invoice.pdf");
        metadata.setContentType(MimeTypeUtils.parseMimeType("application/pdf"));
        pdf.setMetadata(metadata);
        byte[] bytes = "%PDF-1.7 invoice".getBytes(StandardCharsets.UTF_8);
        pdf.setData(Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(bytes)));

        call(() -> bridge.sendInvoiceMail(this.tenant, subscription, invoice, Optional.of(pdf)));

        ArgumentCaptor<Optional<Blob>> attachment = ArgumentCaptor.forClass(Optional.class);
        ArgumentCaptor<Message> message = ArgumentCaptor.forClass(Message.class);
        verify(this.messages, times(2)).sendMessage(eq(this.notificationTenant), message.capture(), attachment.capture());
        assertThat(message.getValue().getBody()).isEqualTo("template:invoice");
        assertThat(message.getValue().getVars()).doesNotContainKey("paymentmethod");
        Blob joined = attachment.getValue().orElseThrow();
        assertThat(joined.getMetadata().getFilename()).isEqualTo("invoice.pdf");
        assertThat(joined.getMetadata().getContentType().toString()).isEqualTo("application/pdf");
        assertThat(joined.getMetadata().getSize()).isEqualTo(bytes.length);
        assertThat(joined.toBytes().block()).isEqualTo(bytes);

        assertOnlyThePlatformIssuerWasSeen(2, "energie-demo");
    }

    @Test
    @DisplayName("support: MessageSenderAdapter, welcome and message to the internal teams")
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
    @DisplayName("support: a ticket that is not a sign-up sends nothing; a null field yields an error, not an exception")
    void supportBusinessNotificationEdges() {
        var bridge = this.bridges.supportMessageSenderBridge();
        Ticket other = new Ticket();
        other.setId("t2");
        call(() -> bridge.sendBusinessNotificationMessage(other));
        verify(this.messages, never()).sendMessage(any(), any(), any());

        // Map.of rejects a null value: in the original Mono.fromCallable it was an error
        // signal, which TicketManager catches and logs. The bridge must not throw at assembly.
        Mono<Void> withoutPhone = bridge.sendBusinessNotificationMessage(subscriptionTicket(null));
        assertThatThrownBy(() -> call(() -> withoutPhone)).isInstanceOf(NullPointerException.class);
    }

    @Test
    @DisplayName("system: NotificationRepositoryAdapter, six notifications de run, errors avalees")
    void systemNotificationRepositoryBridge() {
        var bridge = this.bridges.systemNotificationRepositoryBridge();
        Job job = new Job();
        job.setName("prevision");
        JobRun run = new JobRun();
        run.setId("r1");
        Workflow workflow = new Workflow();
        workflow.setName("chain");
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
        assertThat(notification.getAllValues().get(5).getBody()).isEqualTo("Run w1 for workflow chain has failed");
        assertThat(notification.getAllValues()).extracting(Notification::getTo).containsOnly("claire");
        assertOnlyThePlatformIssuerWasSeen(6, "energie-demo");
        // Without the ids of a page, no link.
        assertThat(notification.getAllValues()).extracting(Notification::getLink).containsOnlyNulls();

        // A lost notification never makes the run fail: unknown tenant, manager in error.
        call(() -> bridge.startedJobRun(tenant("unknown"), "claire", job, run));
        when(this.notifications.sendNotification(any(), any())).thenReturn(Mono.error(new IllegalStateException("mailbox full")));
        call(() -> bridge.completeJobRun(this.tenant, "claire", job, run));
    }

    @Test
    @DisplayName("system: a run notification links to the run's page in the console")
    void aRunNotificationLinksToItsRun() {
        var bridge = this.bridges.systemNotificationRepositoryBridge();
        Job job = new Job();
        job.setId("j1");
        job.setProjectId("p1");
        Job withoutProject = new Job();
        withoutProject.setId("j2");
        JobRun run = new JobRun();
        run.setId("r1");
        Workflow workflow = new Workflow();
        workflow.setId("f1");
        workflow.setProjectId("p1");
        WorkflowRun workflowRun = new WorkflowRun();
        workflowRun.setId("w1");

        call(() -> bridge.failedJobRun(this.tenant, "claire", job, run));
        call(() -> bridge.failedJobRun(this.tenant, "claire", withoutProject, run));
        call(() -> bridge.completeWorkflowRun(this.tenant, "claire", workflow, workflowRun));

        ArgumentCaptor<Notification> notification = ArgumentCaptor.forClass(Notification.class);
        verify(this.notifications, times(3)).sendNotification(eq(this.notificationTenant), notification.capture());
        assertThat(notification.getAllValues()).extracting(Notification::getLink).containsExactly(
                "/projects/p1/jobs/j1/runs/r1", "/jobs/j2/runs/r1", "/projects/p1/workflows/f1/runs/w1");
    }

    @Test
    @DisplayName("tenant unknown to notification: TENANT_NOT_FOUND before the manager")
    void anUnknownTenantIsRefusedBeforeTheManager() {
        assertNamedError(() -> call(() -> this.bridges.supportMessageSenderBridge()
                .sendWelcomeMail(tenant("unknown"), "Claire", "claire@energie.test")), "TENANT_NOT_FOUND");
        verify(this.messages, never()).sendMessage(any(), any(), any());
    }

    /**
     * The other tests simulate {@code MessageManager}: so they do not see what the real
     * manager does with the sending. Here everything is real down to the SMTP transport — bridge,
     * {@code InternalCall}, {@code MessageManager} and its issuer check, FreeMarker template,
     * {@code SimpleMailMessageChannelAdapterImpl} — and only {@code doSend} is replaced, to record
     * on which thread it runs. The bridge is called from a non-blocking Reactor thread, as from
     * the event loop or the R2DBC driver thread ({@code POST /tickets}): the sending,
     * which blocks, must not stay there.
     */
    @Test
    @DisplayName("support: the welcome, from the bridge to the SMTP server, is never sent on a non-blocking thread")
    void theWelcomeMailNeverBlocksTheCallerThread() {
        List<String> threads = new ArrayList<>();
        List<Boolean> nonBlockingThreads = new ArrayList<>();
        List<String> recipients = new ArrayList<>();
        JavaMailSenderImpl smtp = new JavaMailSenderImpl() {
            @Override
            protected void doSend(MimeMessage[] mimeMessages, Object[] originalMessages) {
                for (MimeMessage mimeMessage : mimeMessages) {
                    threads.add(Thread.currentThread().getName());
                    nonBlockingThreads.add(Schedulers.isInNonBlockingThread());
                    try {
                        recipients.add(mimeMessage.getAllRecipients()[0].toString());
                    } catch (MessagingException e) {
                        throw new IllegalStateException(e);
                    }
                }
            }
        };
        SharedPublicUrlsProperties urls = new SharedPublicUrlsProperties();
        urls.setConsole("https://console.graal.test");
        urls.setDocumentation("https://docs.graal.test");
        // The real "platform administrator" rule (AbstractRbacService): InternalCall carries
        // platform-admin, and that is what opens MessageManager.sendMessage since 2026-10-03.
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

        assertThat(recipients).containsExactly("claire@energie.test");
        assertThat(nonBlockingThreads)
                .as("SMTP send on the non-blocking thread %s — it must go out on boundedElastic", threads)
                .containsExactly(false);
        assertThat(threads.getFirst()).startsWith("boundedElastic-");
    }

    /**
     * Debt 27 (2026-10-06): the invoice email had never been sent, for lack of an
     * {@code invoice.html} template. Everything is real down to the SMTP transport, as above — bridge, application
     * mapper WITH the billing mixins (keys {@code start_period}, {@code total.amount}…),
     * {@code MessageManager}, FreeMarker, {@code SimpleMailMessageChannelAdapterImpl} — and the
     * {@code MimeMessage} actually built is read back: subject, HTML body, PDF attachment.
     */
    @Test
    @DisplayName("billing: the invoice email is rendered by the real template and goes out with its PDF")
    void theInvoiceMailIsRenderedAndSentWithItsPdf() throws Exception {
        List<MimeMessage> sentList = new ArrayList<>();
        JavaMailSenderImpl smtp = new JavaMailSenderImpl() {
            @Override
            protected void doSend(MimeMessage[] mimeMessages, Object[] originalMessages) {
                capture(sentList, mimeMessages);
            }
        };
        JsonMapper.Builder builder = JsonMapper.builder();
        graal.systems.billing.json.CoreJacksonConfigurer.configure(builder);
        JsonMapper billingMapper = builder.build();
        NotificationBridges real = realBridges(smtp, billingMapper);

        Subscription subscription = new Subscription();
        Contact contact = contact();
        contact.setPassword("must-not-leak");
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
        byte[] bytes = "%PDF-1.7 invoice INV-2026-0042".getBytes(StandardCharsets.UTF_8);
        pdf.setData(Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(bytes)));

        call(() -> real.billingMessageSenderBridge().sendInvoiceMail(this.tenant, subscription, invoice, Optional.of(pdf)));

        assertThat(sentList).hasSize(1);
        MimeMessage mail = sentList.getFirst();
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
        assertThat(html).as("HTML body of the email").isNotNull();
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
                // HTML escaping is automatic: a company name injects no tag.
                .contains("Energie &lt;SA&gt;").doesNotContain("Energie <SA>")
                .doesNotContain("must-not-leak")
                .doesNotContain("${");
        assertThat(joined).as("piece jointe PDF").isNotNull();
        assertThat(joined.getFileName()).isEqualTo("INV-2026-0042.pdf");
        assertThat(joined.getContentType()).startsWith("application/pdf");
        assertThat(joined.getInputStream().readAllBytes()).isEqualTo(bytes);
    }

    /**
     * The template holds without the optional fields: an invoice without period or subtotals, a
     * contact without a first name, a company without a name — FreeMarker throws on any missing variable.
     */
    @Test
    @DisplayName("billing: the invoice email renders with only the mandatory fields")
    void theInvoiceMailRendersWithoutOptionalFields() throws Exception {
        List<MimeMessage> sentList = new ArrayList<>();
        JavaMailSenderImpl smtp = new JavaMailSenderImpl() {
            @Override
            protected void doSend(MimeMessage[] mimeMessages, Object[] originalMessages) {
                capture(sentList, mimeMessages);
            }
        };
        JsonMapper.Builder builder = JsonMapper.builder();
        graal.systems.billing.json.CoreJacksonConfigurer.configure(builder);
        NotificationBridges real = realBridges(smtp, builder.build());
        Subscription subscription = new Subscription();
        Contact contact = new Contact();
        contact.setEmail("accounting@energie.test");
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

        assertThat(sentList).hasSize(1);
        List<jakarta.mail.Part> parts = new ArrayList<>();
        leaves(sentList.getFirst(), parts);
        assertThat(parts).anySatisfy(p -> {
            assertThat(p.isMimeType("text/html")).isTrue();
            assertThat((String) p.getContent()).contains("Hello,").contains("INV-1").doesNotContain("Billing period");
        });
    }

    /**
     * An invoice WITHOUT a document — PDF generation is disabled (R3.1): the email is sent all the
     * same, without attachment, and says that the PDF will be in the console (debt 27, 2026-10-06;
     * before, it failed on the empty blob). Same real chain as above.
     */
    @Test
    @DisplayName("billing: an invoice without a document goes out without an attachment and points to the console")
    void theInvoiceMailWithoutDocumentIsSentWithoutAttachment() throws Exception {
        List<MimeMessage> sentList = new ArrayList<>();
        JavaMailSenderImpl smtp = new JavaMailSenderImpl() {
            @Override
            protected void doSend(MimeMessage[] mimeMessages, Object[] originalMessages) {
                capture(sentList, mimeMessages);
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

        assertThat(sentList).hasSize(1);
        MimeMessage mail = sentList.getFirst();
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

    /** Real bridge on a real {@code MessageManager}, down to the given {@code JavaMailSender}. */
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
     * What {@code JavaMailSenderImpl.doSend} would do before the transport: {@code saveChanges}
     * computes the headers ({@code Content-Type} of the parts included), without which the reread message
     * has no type yet.
     */
    private static void capture(List<MimeMessage> sentList, MimeMessage[] mimeMessages) {
        for (MimeMessage mimeMessage : mimeMessages) {
            try {
                mimeMessage.saveChanges();
            } catch (MessagingException e) {
                throw new IllegalStateException(e);
            }
            sentList.add(mimeMessage);
        }
    }

    /** The leaves of a MIME message (body and attachments), in order. */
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
     * {@code MessageManager.sendMessage} rejects any issuer that is not the platform realm: the
     * bridge must present it with that of the internal token, not the user who triggered the sending.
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
