// SPDX-License-Identifier: Apache-2.0
package graal.systems.notification.mail;

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.secrets.EncryptedMetadataTenantSecretStore;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.MailNotification;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.system.domain.notifications.MailNotificationProcessor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Les alertes de run par courriel (registre F3.10, 2026-10-10), jusqu'au serveur SMTP : un SMTP dans
 * le processus ({@link SmtpSink}) reçoit vraiment le message. Avant, sans métadonnées
 * {@code notification-mail-*} sur le locataire (tous les locataires), l'envoi levait une NPE avalée.
 */
class RunAlertMailTest {

    /** Le message reçu, relu comme le lirait un client de messagerie (sujet et texte décodés). */
    private static String[] read(SmtpSink.Received received) throws Exception {
        jakarta.mail.internet.MimeMessage message = new jakarta.mail.internet.MimeMessage(
                jakarta.mail.Session.getInstance(new java.util.Properties()),
                new java.io.ByteArrayInputStream(received.data().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)));
        return new String[]{message.getSubject(), String.valueOf(message.getContent())};
    }

    private static ObjectProvider<JavaMailSender> platform(int port) {
        JavaMailSenderImpl sender = new JavaMailSenderImpl();
        sender.setHost("127.0.0.1");
        sender.setPort(port);
        StaticListableBeanFactory factory = new StaticListableBeanFactory();
        factory.addBean("mail", sender);
        return factory.getBeanProvider(JavaMailSender.class);
    }

    private static Job job() {
        Job job = new Job();
        job.setId("job-1");
        job.setName("ingestion-conso");
        job.setProjectId("p-1");
        return job;
    }

    private static JobRun run() {
        JobRun run = new JobRun();
        run.setId("run-42");
        run.setName("cron-20261010-0300");
        run.setStatus("failed");
        return run;
    }

    @Test
    @DisplayName("un locataire SANS SMTP à lui : l'alerte d'échec part par le SMTP de la plateforme, sujet et texte nommés, lien vers la console")
    void platformSmtp() throws Exception {
        try (SmtpSink sink = new SmtpSink()) {
            MailNotificationProcessor processor = new MailNotificationProcessor(platform(sink.port()),
                    new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef"), "alertes@graal.test", "https://app.graal.test");
            Tenant tenant = new Tenant();
            tenant.setId("energie-demo");
            MailNotification mail = new MailNotification();
            mail.setTo("astreinte@energie.test");

            processor.onFailure(mail, tenant, job(), run());

            assertThat(sink.received()).hasSize(1);
            SmtpSink.Received m = sink.received().getFirst();
            assertThat(m.from()).contains("alertes@graal.test");
            assertThat(m.to()).singleElement().asString().contains("astreinte@energie.test");
            String[] read = read(m);
            assertThat(read[0]).isEqualTo("[graal] Job « ingestion-conso » : failed");
            assertThat(read[1]).contains("run_id : run-42").contains("event : run.failed")
                    .contains("https://app.graal.test/energie-demo/projects/p-1/jobs/job-1/runs/run-42");
        }
    }

    @Test
    @DisplayName("un locataire AVEC son SMTP : il est utilisé, son expéditeur aussi ; une alerte de WORKFLOW part de même ; sans destinataire, rien")
    void tenantSmtp() throws Exception {
        try (SmtpSink tenantSink = new SmtpSink(); SmtpSink platformSink = new SmtpSink()) {
            MailNotificationProcessor processor = new MailNotificationProcessor(platform(platformSink.port()),
                    new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef"), "alertes@graal.test", "");
            Tenant tenant = new Tenant();
            tenant.setId("energie-demo");
            Metadata metadata = new Metadata();
            metadata.set("notification-mail-host", "127.0.0.1");
            metadata.set("notification-mail-port", String.valueOf(tenantSink.port()));
            metadata.set("notification-mail-from", "data@energie.test");
            tenant.setMetadata(metadata);
            MailNotification mail = new MailNotification();
            mail.setTo("astreinte@energie.test");
            mail.setSubject("Prévisions en échec");
            Workflow workflow = new Workflow();
            workflow.setId("wf-1");
            workflow.setName("previsions");
            workflow.setProjectId("p-1");
            WorkflowRun run = new WorkflowRun();
            run.setId("wr-7");
            run.setStatus("failed");

            processor.onFailure(mail, tenant, workflow, run);
            processor.onFailure(new MailNotification(), tenant, workflow, run);

            assertThat(platformSink.received()).isEmpty();
            assertThat(tenantSink.received()).hasSize(1);
            SmtpSink.Received m = tenantSink.received().getFirst();
            assertThat(m.from()).contains("data@energie.test");
            String[] read = read(m);
            assertThat(read[0]).isEqualTo("Prévisions en échec");
            assertThat(read[1]).contains("event : workflow_run.failed").contains("run_id : wr-7");
        }
    }
}
