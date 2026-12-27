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
import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.ByteBufferBlob;
import graal.systems.core.CreditCardDetails;
import graal.systems.core.PaymentMethod;
import graal.systems.core.SepaDetails;
import graal.systems.core.SharedConstants;
import graal.systems.core.Tenant;
import graal.systems.core.TrialDetails;
import graal.systems.notification.Message;
import graal.systems.notification.Notification;
import graal.systems.notification.StandardErrorCodes;
import graal.systems.notification.port.MessageManagerInputPort;
import graal.systems.notification.port.NotificationManagerInputPort;
import graal.systems.notification.port.TenantManagerInputPort;
import graal.systems.support.SubscriptionDetails;
import graal.systems.support.Ticket;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The bridges to the <strong>notification</strong> domain: billing and sign-up e-mails,
 * message to the internal teams, run notifications.
 *
 * <h2>What is replaced</h2>
 * <p>{@code billing/extensions/remote-notification}, {@code support/extensions/remote-notification}
 * and {@code system/extensions/remote-notification}: 3 adapters, 10 methods, which posted to
 * {@code /api/v1/messages} (multipart) and {@code /api/v1/notifications} of the same process. The
 * four e-mail sends went out in {@code Mono.fromCallable} <em>without</em>
 * {@code subscribeOn}: a blocking HTTP call on the event loop, to itself.</p>
 *
 * <h2>What still blocks, and where</h2>
 * <p>The bridge waits for nothing itself, but it calls {@code MessageManager} on the thread of its
 * caller — the server loop, or the thread of the R2DBC driver when sign-up comes in through
 * {@code POST /tickets}. At the end, {@code JavaMailSender.send} waits for the SMTP server: it is
 * {@code SimpleMailMessageChannelAdapterImpl} that moves it to {@code boundedElastic} through
 * {@code Blocking.call}, at the source, which also covers {@code POST /messages}. Verified end to
 * end, real bridge and real manager, by
 * {@code NotificationBridgesTest#theWelcomeMailNeverBlocksTheCallerThread}.</p>
 *
 * <h2>Same semantics as the HTTP call</h2>
 * <ul>
 *   <li><strong>Identity</strong>: {@code MessageManager.sendMessage} only accepts the platform
 *       issuer ({@code isAdmin()} on {@code realms/admin}) — it was the internal token that gave it
 *       that, it is {@link InternalCall} that gives it;</li>
 *   <li><strong>Tenant</strong>: re-read by notification's {@link TenantManagerInputPort},
 *       {@code TENANT_NOT_FOUND} if missing — including {@code graal-admin} for the message to the
 *       teams;</li>
 *   <li><strong>Template variables</strong>: over HTTP, {@code vars} went through JSON — the caller
 *       serialized the message with the application's {@code ObjectMapper}, the handler read it back
 *       with the same one. The FreeMarker templates therefore read maps with the JSON keys, not
 *       Java beans. The bridge does the same round trip, with the same mapper;</li>
 *   <li><strong>Errors</strong>: the message is built inside the {@code Mono}, as in the original
 *       {@code Mono.fromCallable} — a {@code Map.of} that meets a null value returns
 *       an error signal, which the caller catches (support logs and carries on); run
 *       notifications swallow every error, exactly as before.</li>
 * </ul>
 *
 * <h2>Accepted deviation</h2>
 * <p>The attachment of an invoice is read by {@link Blob#toBytes()} (join at the right size)
 * and no longer by {@code toInputStream()}, whose {@code reduce(DataBuffer::write)} overflows as soon as
 * the stream exceeds the first buffer — the defect described on {@code ByteBufferBlob#toBytes}. Its
 * size is that of the bytes, where the multipart part announced none.</p>
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
public class NotificationBridges {

    static final String NO_REPLY = "no-reply@graal.systems";

    private final InternalCall internalCall;
    private final TenantManagerInputPort tenants;
    private final MessageManagerInputPort messages;
    private final NotificationManagerInputPort notifications;
    private final ObjectMapper objectMapper;

    public NotificationBridges(InternalCall internalCall,
                               TenantManagerInputPort tenants,
                               MessageManagerInputPort messages,
                               NotificationManagerInputPort notifications,
                               ObjectMapper objectMapper) {
        this.internalCall = internalCall;
        this.tenants = tenants;
        this.messages = messages;
        this.notifications = notifications;
        this.objectMapper = objectMapper;
    }

    // ── The two routes formerly called ──────────────────────────────────────────────────────────

    /**
     * {@code POST /messages}: the message is built at subscription, then goes through JSON like
     * the original multipart body {@code message.json}.
     */
    Mono<Void> sendMessage(String tenantId, Supplier<Message> message, Optional<Blob> attachment) {
        return this.internalCall.as(tenantId, Mono.fromSupplier(message)
                .map(this::asReadByTheHandler)
                .flatMap(m -> tenant(tenantId).flatMap(t -> this.messages.sendMessage(t, m, attachment)))
                .then());
    }

    /** {@code POST /notifications}. */
    Mono<Void> sendNotification(Tenant tenant, Notification notification) {
        return this.internalCall.as(tenant.getId(), tenant(tenant.getId())
                .flatMap(t -> this.notifications.sendNotification(t, notification)));
    }

    /** What the handler read back: the message as the {@code ObjectMapper} wrote it. */
    private Message asReadByTheHandler(Message message) {
        return this.objectMapper.readValue(this.objectMapper.writeValueAsBytes(message), Message.class);
    }

    /** What notification's {@code TenantWebArgumentResolver} did with the {@code X-Tenant} header. */
    private Mono<Tenant> tenant(String tenantId) {
        return this.tenants.findTenantById(tenantId)
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.TENANT_NOT_FOUND.wrapAsException(tenantId)));
    }

    private static Message mail(String template, String subject, String to, Map<String, Object> vars) {
        Message message = new Message();
        message.setBody("template:" + template);
        message.setSubject(subject);
        message.setFrom(NO_REPLY);
        message.setTo("mail:" + to);
        message.setVars(vars);
        return message;
    }

    // ── billing ─────────────────────────────────────────────────────────────────────────────────

    @Bean
    public graal.systems.billing.adapter.MessageSenderAdapter billingMessageSenderBridge() {
        return new graal.systems.billing.adapter.MessageSenderAdapter() {
            @Override
            public Mono<Void> sendBillingNotificationMail(Tenant tenant, Subscription subscription, Invoice invoice,
                                                          PaymentMethod favoriteOrDefaultPaymentMethod) {
                return Mono.defer(() -> sendMessage(tenant.getId(), () -> {
                    log.info("Send billing notification mail to {}", subscription.getContact().getEmail());
                    // "paymentmethod" carries the company: that is what the Feign adapter sent,
                    // and the templates were written against it. Reproduced, not fixed.
                    return mail("billing-notification",
                            "Billing Statement Available [Account: " + tenant.getId() + "]",
                            subscription.getContact().getEmail(),
                            Map.of(
                                    "contact", subscription.getContact(),
                                    "company", subscription.getCompany(),
                                    "paymentmethod", subscription.getCompany(),
                                    "tenant_id", tenant.getId(),
                                    "invoice", invoice));
                }, Optional.empty()));
            }

            @Override
            public Mono<Void> sendInvoiceMail(Tenant tenant, Subscription subscription, Invoice invoice,
                                              Optional<Blob> attachment) {
                // Without a document (PDF generation cut off, R3.1), the e-mail goes out without an attachment and
                // the template points to the console ("pdf_attached" false) — debt 27, 2026-10-06.
                Mono<Optional<Blob>> joined = attachment
                        .map(blob -> blob.toBytes().map(bytes -> Optional.of(copyOf(blob, bytes))))
                        .orElseGet(() -> Mono.just(Optional.empty()));
                return joined.flatMap(pdf -> sendMessage(tenant.getId(), () -> {
                    log.info("Send invoice mail to {}", subscription.getContact().getEmail());
                    // A subject specific to the paid invoice (debt 27, 2026-10-06): it repeated word
                    // for word that of the billing notice, without the invoice number.
                    return mail("invoice",
                            "Invoice " + invoice.getId() + " paid [Account: " + tenant.getId() + "]",
                            subscription.getContact().getEmail(),
                            Map.of(
                                    "contact", subscription.getContact(),
                                    "company", subscription.getCompany(),
                                    "tenant_id", tenant.getId(),
                                    "invoice", invoice,
                                    "pdf_attached", pdf.isPresent()));
                }, pdf));
            }
        };
    }

    /** The attachment as the multipart part delivered it: name, type, bytes. */
    private static Blob copyOf(Blob attachment, byte[] bytes) {
        BlobMetadata metadata = new BlobMetadata();
        metadata.setFilename(attachment.getMetadata().getFilename());
        metadata.setContentType(attachment.getMetadata().getContentType());
        metadata.setSize((long) bytes.length);
        ByteBufferBlob blob = new ByteBufferBlob();
        blob.setMetadata(metadata);
        blob.setData(Flux.defer(() -> Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(bytes))));
        return blob;
    }

    // ── support ─────────────────────────────────────────────────────────────────────────────────

    @Bean
    public graal.systems.support.adapter.MessageSenderAdapter supportMessageSenderBridge() {
        return new graal.systems.support.adapter.MessageSenderAdapter() {
            @Override
            public Mono<Void> sendWelcomeMail(Tenant tenant, String firstname, String email) {
                return Mono.defer(() -> sendMessage(tenant.getId(), () -> {
                    log.info("Send the welcome message of tenant {}", tenant.getId());
                    return mail("welcome", "Welcome on GraalSystems!", email,
                            Map.of("tenant", tenant.getId(), "firstname", firstname));
                }, Optional.empty()));
            }

            /**
             * The message to the internal teams, on the platform tenant. A ticket that is not
             * a sign-up produces nothing, as before.
             */
            @Override
            public Mono<Void> sendBusinessNotificationMessage(Ticket ticket) {
                return Mono.defer(() -> businessNotification(ticket));
            }

            private Mono<Void> businessNotification(Ticket ticket) {
                if (!(ticket.getDetails() instanceof SubscriptionDetails details)) {
                    return Mono.empty();
                }
                return sendMessage(SharedConstants.ADMIN_TENANT, () -> {
                    Message message = new Message();
                    message.setBody("template:tenant_new");
                    message.setTo("teams:internal");
                    String company = details.getCompany() != null && StringUtils.isNotBlank(details.getCompany().getName())
                            ? details.getCompany().getName() : "Not defined";
                    message.setVars(Map.of(
                            "company", company,
                            "firstname", details.getContact().getFirstName(),
                            "lastname", details.getContact().getLastName(),
                            "email", details.getContact().getEmail(),
                            "phone", details.getContact().getPhone(),
                            "payment_method", paymentMethodLabel(details.getPaymentMethod().getDetails()),
                            "ticket_id", ticket.getId()));
                    log.info("Send business notification to internal teams");
                    return message;
                }, Optional.empty());
            }
        };
    }

    static String paymentMethodLabel(Object paymentDetails) {
        if (paymentDetails instanceof CreditCardDetails) {
            return "Credit card";
        } else if (paymentDetails instanceof SepaDetails) {
            return "SEPA";
        } else if (paymentDetails instanceof TrialDetails) {
            return "Trial";
        }
        return "Unknown";
    }

    // ── system ──────────────────────────────────────────────────────────────────────────────────

    /**
     * Run notifications. A lost notification must never make the run that triggers it
     * fail: every error is logged and swallowed, as the Feign adapter did.
     */
    @Bean
    public graal.systems.system.adapter.NotificationRepositoryAdapter systemNotificationRepositoryBridge() {
        return new graal.systems.system.adapter.NotificationRepositoryAdapter() {
            @Override
            public Mono<Void> startedJobRun(Tenant tenant, String userId, Job job, JobRun run) {
                return notify(tenant, userId, jobLink(job, run), "success", "Job started!",
                        "Run " + run.getId() + " for job " + job.getName() + " has started");
            }

            @Override
            public Mono<Void> completeJobRun(Tenant tenant, String userId, Job job, JobRun run) {
                return notify(tenant, userId, jobLink(job, run), "success", "Job completed!",
                        "Run " + run.getId() + " for job " + job.getName() + " is completed");
            }

            @Override
            public Mono<Void> failedJobRun(Tenant tenant, String userId, Job job, JobRun run) {
                return notify(tenant, userId, jobLink(job, run), "failed", "Job failed!",
                        "Run " + run.getId() + " for job " + job.getName() + " has failed");
            }

            @Override
            public Mono<Void> startedWorkflowRun(Tenant tenant, String userId, Workflow workflow, WorkflowRun run) {
                return notify(tenant, userId, workflowLink(workflow, run), "success", "Workflow started!",
                        "Run " + run.getId() + " for workflow " + workflow.getName() + " has started");
            }

            @Override
            public Mono<Void> completeWorkflowRun(Tenant tenant, String userId, Workflow workflow, WorkflowRun run) {
                return notify(tenant, userId, workflowLink(workflow, run), "success", "Workflow completed!",
                        "Run " + run.getId() + " for workflow " + workflow.getName() + " is completed");
            }

            @Override
            public Mono<Void> failedWorkflowRun(Tenant tenant, String userId, Workflow workflow, WorkflowRun run) {
                return notify(tenant, userId, workflowLink(workflow, run), "failed", "Workflow failed!",
                        "Run " + run.getId() + " for workflow " + workflow.getName() + " has failed");
            }

            private Mono<Void> notify(Tenant tenant, String userId, String link, String icon, String subject, String body) {
                Notification notification = new Notification();
                notification.setIcon(icon);
                notification.setBody(body);
                notification.setSubject(subject);
                notification.setTo(userId);
                notification.setLink(link);
                log.debug("Create notification {}", notification);
                return Mono.defer(() -> sendNotification(tenant, notification))
                        .onErrorResume(ex -> {
                            log.error("Can not send notification", ex);
                            return Mono.empty();
                        });
            }
        };
    }

    // The console's routes under /$tenant. A job without a project keeps the older address, which
    // finds the project; a workflow run has no such address.

    private static String jobLink(Job job, JobRun run) {
        if (job.getId() == null || run.getId() == null) {
            return null;
        }
        String project = job.getProjectId() == null ? "" : "/projects/" + job.getProjectId();
        return project + "/jobs/" + job.getId() + "/runs/" + run.getId();
    }

    private static String workflowLink(Workflow workflow, WorkflowRun run) {
        if (workflow.getProjectId() == null || workflow.getId() == null || run.getId() == null) {
            return null;
        }
        return "/projects/" + workflow.getProjectId() + "/workflows/" + workflow.getId() + "/runs/" + run.getId();
    }
}
