package graal.systems.system.domain.notifications;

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

import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.MailNotification;
import graal.systems.system.Notification;
import graal.systems.system.NotificationProcessor;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Les alertes par courriel d'un job ou d'un workflow ({@code notifications.on_*} de type {@code mail}).
 *
 * <p>2026-10-10 (registre F3.10) : le SMTP était lu UNIQUEMENT dans les métadonnées du locataire
 * ({@code notification-mail-*}), sans défaut ; un locataire qui ne les avait pas — tous, en pratique —
 * levait une NPE avalée par le journal, et le mot de passe, scellé par le coffre (sa clé finit par
 * {@code -password}), partait chiffré au serveur. Désormais :
 * <ul>
 *   <li>le SMTP du LOCATAIRE s'il est configuré ({@code notification-mail-host}), mot de passe OUVERT
 *   par le coffre, {@code auth}/{@code starttls} posés selon qu'il y a un identifiant ;</li>
 *   <li>sinon celui de la PLATEFORME ({@code spring.mail}, le même que les courriels de la plateforme) ;</li>
 *   <li>expéditeur : {@code notification-mail-from} du locataire, sinon {@code graal.notifications.mail.from} ;</li>
 *   <li>texte : le contenu de {@link AlertPayload} (job ou workflow, run, statut, lien vers la console) ;
 *   sujet par défaut s'il n'est pas donné.</li>
 * </ul>
 * L'appelant ({@code NotificationManager}) est déjà hors de la boucle d'événements (boundedElastic).
 */
@Slf4j
@Service
public class MailNotificationProcessor implements NotificationProcessor {

    /** {@code graal.notifications.deliveries} ; facultatif : les tests construisent ce processeur à la main. */
    private NotificationDeliveries metrics = new NotificationDeliveries(null);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMeterRegistry(io.micrometer.core.instrument.MeterRegistry meterRegistry) {
        this.metrics = new NotificationDeliveries(meterRegistry);
    }

    private final ObjectProvider<JavaMailSender> platformSender;
    private final TenantSecretStore secretStore;
    private final String defaultFrom;
    private final String console;

    @Autowired
    public MailNotificationProcessor(@Lazy ObjectProvider<JavaMailSender> platformSender, @Lazy TenantSecretStore secretStore,
                                     @Value("${graal.notifications.mail.from:no-reply@graal.systems}") String defaultFrom,
                                     @Value("${public.urls.console:}") String console) {
        this.platformSender = platformSender;
        this.secretStore = secretStore;
        this.defaultFrom = defaultFrom;
        this.console = console;
    }

    @Override
    public void onStart(Notification notification, Tenant tenant, Job job, JobRun jobRun) {
        if (notification instanceof MailNotification mail) {
            this.metrics.record("mail", "start", send(mail, tenant, AlertPayload.of(tenant, job, jobRun, "start", this.console)));
        }
    }

    @Override
    public void onSuccess(Notification notification, Tenant tenant, Job job, JobRun jobRun) {
        if (notification instanceof MailNotification mail) {
            this.metrics.record("mail", "success", send(mail, tenant, AlertPayload.of(tenant, job, jobRun, "success", this.console)));
        }
    }

    @Override
    public void onFailure(Notification notification, Tenant tenant, Job job, JobRun jobRun) {
        if (notification instanceof MailNotification mail) {
            this.metrics.record("mail", "failure", send(mail, tenant, AlertPayload.of(tenant, job, jobRun, "failure", this.console)));
        }
    }

    @Override
    public void onStart(Notification notification, Tenant tenant, Workflow workflow, WorkflowRun workflowRun) {
        if (notification instanceof MailNotification mail) {
            this.metrics.record("mail", "start", send(mail, tenant, AlertPayload.of(tenant, workflow, workflowRun, "start", this.console)));
        }
    }

    @Override
    public void onSuccess(Notification notification, Tenant tenant, Workflow workflow, WorkflowRun workflowRun) {
        if (notification instanceof MailNotification mail) {
            this.metrics.record("mail", "success", send(mail, tenant, AlertPayload.of(tenant, workflow, workflowRun, "success", this.console)));
        }
    }

    @Override
    public void onFailure(Notification notification, Tenant tenant, Workflow workflow, WorkflowRun workflowRun) {
        if (notification instanceof MailNotification mail) {
            this.metrics.record("mail", "failure", send(mail, tenant, AlertPayload.of(tenant, workflow, workflowRun, "failure", this.console)));
        }
    }

    @Override
    public void onAlert(Notification notification, Tenant tenant, Map<String, Object> payload) {
        if (notification instanceof MailNotification mail) {
            this.metrics.record("mail", "alert", send(mail, tenant, payload));
        }
    }

    @Override
    public List<Class> getSupportedNotificationTypes() {
        return Arrays.asList(MailNotification.class);
    }

    private static String metadata(Tenant tenant, String key) {
        if (tenant.getMetadata() == null || tenant.getMetadata().any() == null) {
            return null;
        }
        Object value = tenant.getMetadata().any().get(key);
        return value == null || StringUtils.isBlank(value.toString()) ? null : value.toString();
    }

    /** Le message, visible du paquet pour les tests. */
    SimpleMailMessage message(MailNotification mail, Tenant tenant, Map<String, Object> payload) {
        SimpleMailMessage message = new SimpleMailMessage();
        String from = metadata(tenant, "notification-mail-from");
        message.setFrom(from == null ? this.defaultFrom : from);
        message.setTo(mail.getTo());
        message.setSubject(StringUtils.isBlank(mail.getSubject()) ? AlertPayload.subject(payload) : mail.getSubject());
        message.setText(AlertPayload.text(payload));
        return message;
    }

    /** L'expéditeur SMTP : celui du locataire s'il en a un, sinon celui de la plateforme (vide : aucun). */
    JavaMailSender sender(Tenant tenant) {
        String host = metadata(tenant, "notification-mail-host");
        if (host == null) {
            return this.platformSender.getIfAvailable();
        }
        JavaMailSenderImpl sender = new JavaMailSenderImpl();
        sender.setHost(host);
        String port = metadata(tenant, "notification-mail-port");
        sender.setPort(port == null ? 587 : Integer.parseInt(port));
        String username = metadata(tenant, "notification-mail-username");
        String password = metadata(tenant, "notification-mail-password");
        Properties props = sender.getJavaMailProperties();
        props.put("mail.transport.protocol", "smtp");
        if (username != null) {
            sender.setUsername(username);
            sender.setPassword(password == null ? null : this.secretStore.open(tenant, "notification-mail-password", password));
            props.put("mail.smtp.auth", "true");
            // Un mot de passe ne part jamais en clair : STARTTLS exigé, pas seulement proposé.
            props.put("mail.smtp.starttls.enable", "true");
            props.put("mail.smtp.starttls.required", "true");
        }
        // Pas de mail.debug : il écrit l'échange SMTP, AUTH compris (identifiants en base64), dans les journaux.
        return sender;
    }

    /** L'historique d'envoi (2026-10-19) ; absent dans les tests unitaires. */
    @lombok.Setter
    @Autowired(required = false)
    @Lazy
    private NotificationDeliveryHistory deliveries;

    /** L'envoi ; rend son issue ({@link NotificationDeliveries}, la métrique) sans jamais lever. */
    String send(MailNotification mail, Tenant tenant, Map<String, Object> payload) {
        if (StringUtils.isBlank(mail.getTo())) {
            log.warn("Alerte {} sans destinataire : ignorée", payload.get("event"));
            return NotificationDeliveries.FAILED;
        }
        try {
            JavaMailSender sender = sender(tenant);
            if (sender == null) {
                log.error("Alerte {} non envoyée : aucun SMTP (ni du locataire {}, ni de la plateforme)", payload.get("event"), tenant.getId());
                record(tenant, payload, graal.systems.system.NotificationDelivery.FAILED, "aucun SMTP configuré");
                return NotificationDeliveries.UNSUPPORTED;
            }
            sender.send(message(mail, tenant, payload));
            log.info("Alerte {} envoyée par courriel (run {})", payload.get("event"), payload.get("run_id"));
            record(tenant, payload, graal.systems.system.NotificationDelivery.DELIVERED, null);
            return NotificationDeliveries.SENT;
        } catch (Exception e) {
            log.error("Alerte {} non envoyée par courriel (run {}) : {}", payload.get("event"), payload.get("run_id"), e.getMessage());
            record(tenant, payload, graal.systems.system.NotificationDelivery.FAILED, e.getClass().getSimpleName());
            return NotificationDeliveries.FAILED;
        }
    }

    /** Détaché : l'historique ne retient pas l'envoi. Ni destinataire ni contenu dans la ligne. */
    private void record(Tenant tenant, Map<String, Object> payload, String outcome, String error) {
        graal.systems.system.NotificationDelivery delivery = NotificationDeliveryHistory.of(payload, "mail", null);
        if (this.deliveries == null || delivery == null) {
            return;
        }
        delivery.setOutcome(outcome);
        delivery.setError(error);
        this.deliveries.record(tenant == null ? null : tenant.getId(), delivery).subscribe();
    }
}
