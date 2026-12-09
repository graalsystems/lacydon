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
 * Les ponts vers le domaine <strong>notification</strong> : courriels de facturation et
 * d'inscription, message aux equipes internes, notifications de run.
 *
 * <h2>Ce qui est remplace</h2>
 * <p>{@code billing/extensions/remote-notification}, {@code support/extensions/remote-notification}
 * et {@code system/extensions/remote-notification} : 3 adaptateurs, 10 methodes, qui postaient sur
 * {@code /api/v1/messages} (multipart) et {@code /api/v1/notifications} du meme processus. Les
 * quatre envois de courriel partaient en {@code Mono.fromCallable} <em>sans</em>
 * {@code subscribeOn} : un appel HTTP bloquant sur la boucle d'evenements, vers soi-meme.</p>
 *
 * <h2>Ce qui bloque encore, et ou</h2>
 * <p>Le pont n'attend rien lui-meme, mais il appelle {@code MessageManager} sur le fil de son
 * appelant — la boucle du serveur, ou le fil du pilote R2DBC quand l'inscription arrive par
 * {@code POST /tickets}. Au bout, {@code JavaMailSender.send} attend le serveur SMTP : c'est
 * {@code SimpleMailMessageChannelAdapterImpl} qui le deporte sur {@code boundedElastic} par
 * {@code Blocking.call}, a la source, ce qui couvre aussi {@code POST /messages}. Verifie de bout en
 * bout, pont reel et gestionnaire reel, par
 * {@code NotificationBridgesTest#theWelcomeMailNeverBlocksTheCallerThread}.</p>
 *
 * <h2>Meme semantique que l'appel HTTP</h2>
 * <ul>
 *   <li><strong>Identite</strong> : {@code MessageManager.sendMessage} n'accepte que l'emetteur
 *       plateforme ({@code isAdmin()} sur {@code realms/admin}) — c'est le jeton interne qui le
 *       lui donnait, c'est {@link InternalCall} qui le lui donne ;</li>
 *   <li><strong>Locataire</strong> : relu par le {@link TenantManagerInputPort} de notification,
 *       {@code TENANT_NOT_FOUND} s'il manque — y compris {@code graal-admin} pour le message aux
 *       equipes ;</li>
 *   <li><strong>Variables du gabarit</strong> : par HTTP, {@code vars} traversait le JSON — l'appelant
 *       serialisait le message avec l'{@code ObjectMapper} de l'application, le handler le relisait
 *       avec le meme. Les gabarits FreeMarker lisent donc des cartes aux cles du JSON, pas des
 *       beans Java. Le pont fait le meme aller-retour, avec le meme mapper ;</li>
 *   <li><strong>Erreurs</strong> : le message est construit dans le {@code Mono}, comme dans le
 *       {@code Mono.fromCallable} d'origine — un {@code Map.of} qui rencontre une valeur nulle rend
 *       un signal d'erreur, que l'appelant rattrape (le support journalise et poursuit) ; les
 *       notifications de run avalent toute erreur, exactement comme avant.</li>
 * </ul>
 *
 * <h2>Ecart assume</h2>
 * <p>La piece jointe d'une facture est lue par {@link Blob#toBytes()} (jointure a la bonne taille)
 * et non plus par {@code toInputStream()}, dont le {@code reduce(DataBuffer::write)} deborde des
 * que le flux depasse le premier tampon — le defaut decrit sur {@code ByteBufferBlob#toBytes}. Sa
 * taille est celle des octets, la ou la partie multipart n'en annoncait aucune.</p>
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

    // ── Les deux routes jadis appelees ──────────────────────────────────────────────────────────

    /**
     * {@code POST /messages} : le message est construit a l'abonnement, puis traverse le JSON comme
     * le corps multipart {@code message.json} d'origine.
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

    /** Ce que le handler relisait : le message tel que l'{@code ObjectMapper} l'a ecrit. */
    private Message asReadByTheHandler(Message message) {
        return this.objectMapper.readValue(this.objectMapper.writeValueAsBytes(message), Message.class);
    }

    /** Ce que {@code TenantWebArgumentResolver} de notification faisait de l'en-tete {@code X-Tenant}. */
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
                    // "paymentmethod" porte la societe : c'est ce que l'adaptateur Feign envoyait,
                    // et les gabarits ont ete ecrits contre cela. Reproduit, pas corrige.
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
                // Sans document (generation PDF coupee, R3.1), le courriel part sans piece jointe et
                // le gabarit renvoie a la console (« pdf_attached » faux) — dette 27, 2026-10-06.
                Mono<Optional<Blob>> joined = attachment
                        .map(blob -> blob.toBytes().map(bytes -> Optional.of(copyOf(blob, bytes))))
                        .orElseGet(() -> Mono.just(Optional.empty()));
                return joined.flatMap(pdf -> sendMessage(tenant.getId(), () -> {
                    log.info("Send invoice mail to {}", subscription.getContact().getEmail());
                    // Sujet propre a la facture payee (dette 27, 2026-10-06) : il reprenait mot
                    // pour mot celui de l'avis de facturation, sans le numero de la facture.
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

    /** La piece jointe telle que la partie multipart la livrait : nom, type, octets. */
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
                    log.info("Send welcome message to {}", email);
                    return mail("welcome", "Welcome on GraalSystems!", email,
                            Map.of("tenant", tenant.getId(), "firstname", firstname));
                }, Optional.empty()));
            }

            /**
             * Le message aux equipes internes, sur le locataire plateforme. Un ticket qui n'est pas
             * une inscription ne produit rien, comme avant.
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
     * Les notifications de run. Une notification perdue ne doit jamais faire echouer le run qui la
     * declenche : toute erreur est journalisee et avalee, comme le faisait l'adaptateur Feign.
     */
    @Bean
    public graal.systems.system.adapter.NotificationRepositoryAdapter systemNotificationRepositoryBridge() {
        return new graal.systems.system.adapter.NotificationRepositoryAdapter() {
            @Override
            public Mono<Void> startedJobRun(Tenant tenant, String userId, Job job, JobRun run) {
                return notify(tenant, userId, "success", "Job started!",
                        "Run " + run.getId() + " for job " + job.getName() + " has started");
            }

            @Override
            public Mono<Void> completeJobRun(Tenant tenant, String userId, Job job, JobRun run) {
                return notify(tenant, userId, "success", "Job completed!",
                        "Run " + run.getId() + " for job " + job.getName() + " is completed");
            }

            @Override
            public Mono<Void> failedJobRun(Tenant tenant, String userId, Job job, JobRun run) {
                return notify(tenant, userId, "failed", "Job failed!",
                        "Run " + run.getId() + " for job " + job.getName() + " has failed");
            }

            @Override
            public Mono<Void> startedWorkflowRun(Tenant tenant, String userId, Workflow workflow, WorkflowRun run) {
                return notify(tenant, userId, "success", "Workflow started!",
                        "Run " + run.getId() + " for workflow " + workflow.getName() + " has started");
            }

            @Override
            public Mono<Void> completeWorkflowRun(Tenant tenant, String userId, Workflow workflow, WorkflowRun run) {
                return notify(tenant, userId, "success", "Workflow completed!",
                        "Run " + run.getId() + " for workflow " + workflow.getName() + " is completed");
            }

            @Override
            public Mono<Void> failedWorkflowRun(Tenant tenant, String userId, Workflow workflow, WorkflowRun run) {
                return notify(tenant, userId, "failed", "Workflow failed!",
                        "Run " + run.getId() + " for workflow " + workflow.getName() + " has failed");
            }

            private Mono<Void> notify(Tenant tenant, String userId, String icon, String subject, String body) {
                Notification notification = new Notification();
                notification.setIcon(icon);
                notification.setBody(body);
                notification.setSubject(subject);
                notification.setTo(userId);
                log.debug("Create notification {}", notification);
                return Mono.defer(() -> sendNotification(tenant, notification))
                        .onErrorResume(ex -> {
                            log.error("Can not send notification", ex);
                            return Mono.empty();
                        });
            }
        };
    }
}
