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
 * The email alerts of a job or a workflow ({@code notifications.on_*} of type {@code mail}).
 *
 * <p>2026-10-10 (registry F3.10): SMTP was read ONLY from the tenant metadata
 * ({@code notification-mail-*}), without a default; a tenant that did not have them — all of them, in practice —
 * threw an NPE swallowed by the log, and the password, sealed by the vault (its key ends in
 * {@code -password}), went to the server encrypted. From now on:
 * <ul>
 *   <li>the TENANT's SMTP if it is configured ({@code notification-mail-host}), password OPENED
 *   by the vault, {@code auth}/{@code starttls} set depending on whether there is a credential;</li>
 *   <li>otherwise the PLATFORM's ({@code spring.mail}, the same as for the platform's emails);</li>
 *   <li>sender: the tenant's {@code notification-mail-from}, otherwise {@code
 *     graal.notifications.mail.from};</li>
 *   <li>text: the content of {@link AlertPayload} (job or workflow, run, status, link to the console);
 *   default subject if none is given.</li>
 * </ul>
 * The caller ({@code NotificationManager}) is already off the event loop (boundedElastic).
 */
@Slf4j
@Service
public class MailNotificationProcessor implements NotificationProcessor {

    /** {@code graal.notifications.deliveries}; optional: the tests build this processor by hand. */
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

    /** The message, package-visible for tests. */
    SimpleMailMessage message(MailNotification mail, Tenant tenant, Map<String, Object> payload) {
        SimpleMailMessage message = new SimpleMailMessage();
        String from = metadata(tenant, "notification-mail-from");
        message.setFrom(from == null ? this.defaultFrom : from);
        message.setTo(mail.getTo());
        message.setSubject(StringUtils.isBlank(mail.getSubject()) ? AlertPayload.subject(payload) : mail.getSubject());
        message.setText(AlertPayload.text(payload));
        return message;
    }

    /** The SMTP sender: the tenant's if it has one, otherwise the platform's (empty: none). */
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
            // A password is never sent in clear text: STARTTLS required, not just offered.
            props.put("mail.smtp.starttls.enable", "true");
            props.put("mail.smtp.starttls.required", "true");
        }
        // No mail.debug: it writes the SMTP exchange, AUTH included (credentials in base64), to the logs.
        return sender;
    }

    /** The send history (2026-10-19); absent in unit tests. */
    @lombok.Setter
    @Autowired(required = false)
    @Lazy
    private NotificationDeliveryHistory deliveries;

    /** The send; returns its outcome ({@link NotificationDeliveries}, the metric) without ever throwing. */
    String send(MailNotification mail, Tenant tenant, Map<String, Object> payload) {
        if (StringUtils.isBlank(mail.getTo())) {
            log.warn("Alert {} without a recipient: ignored", payload.get("event"));
            return NotificationDeliveries.FAILED;
        }
        try {
            JavaMailSender sender = sender(tenant);
            if (sender == null) {
                log.error("Alert {} not sent: no SMTP (neither the tenant's {} nor the platform's)", payload.get("event"), tenant.getId());
                record(tenant, payload, graal.systems.system.NotificationDelivery.FAILED, "no SMTP configured");
                return NotificationDeliveries.UNSUPPORTED;
            }
            sender.send(message(mail, tenant, payload));
            log.info("Alert {} sent by email (run {})", payload.get("event"), payload.get("run_id"));
            record(tenant, payload, graal.systems.system.NotificationDelivery.DELIVERED, null);
            return NotificationDeliveries.SENT;
        } catch (Exception e) {
            log.error("Alert {} not sent by email (run {}): {}", payload.get("event"), payload.get("run_id"), e.getMessage());
            record(tenant, payload, graal.systems.system.NotificationDelivery.FAILED, e.getClass().getSimpleName());
            return NotificationDeliveries.FAILED;
        }
    }

    /** Detached: the history does not hold up the send. Neither recipient nor content in the row. */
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
