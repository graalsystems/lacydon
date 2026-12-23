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
 * Run alerts by email (register F3.10, 2026-10-10), down to the SMTP server: an SMTP inside
 * the process ({@link SmtpSink}) really receives the message. Before, without
 * {@code notification-mail-*} metadata on the tenant (all tenants), sending raised a swallowed NPE.
 */
class RunAlertMailTest {

    /** The message received, read back as a mail client would read it (subject and text decoded). */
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
    @DisplayName("a tenant WITHOUT its own SMTP: the failure alert leaves through the platform SMTP, explicit subject and text, link to the console")
    void platformSmtp() throws Exception {
        try (SmtpSink sink = new SmtpSink()) {
            MailNotificationProcessor processor = new MailNotificationProcessor(platform(sink.port()),
                    new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef"), "alerts@graal.test", "https://app.graal.test");
            Tenant tenant = new Tenant();
            tenant.setId("energie-demo");
            MailNotification mail = new MailNotification();
            mail.setTo("astreinte@energie.test");

            processor.onFailure(mail, tenant, job(), run());

            assertThat(sink.received()).hasSize(1);
            SmtpSink.Received m = sink.received().getFirst();
            assertThat(m.from()).contains("alerts@graal.test");
            assertThat(m.to()).singleElement().asString().contains("astreinte@energie.test");
            String[] read = read(m);
            assertThat(read[0]).isEqualTo("[graal] Job 'ingestion-conso': failed");
            assertThat(read[1]).contains("run_id: run-42").contains("event: run.failed")
                    .contains("https://app.graal.test/energie-demo/projects/p-1/jobs/job-1/runs/run-42");
        }
    }

    @Test
    @DisplayName("a tenant WITH its own SMTP: it is used, its sender too; a WORKFLOW alert leaves the same way; without a recipient, nothing")
    void tenantSmtp() throws Exception {
        try (SmtpSink tenantSink = new SmtpSink(); SmtpSink platformSink = new SmtpSink()) {
            MailNotificationProcessor processor = new MailNotificationProcessor(platform(platformSink.port()),
                    new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef"), "alerts@graal.test", "");
            Tenant tenant = new Tenant();
            tenant.setId("energie-demo");
            Metadata metadata = new Metadata();
            metadata.set("notification-mail-host", "127.0.0.1");
            metadata.set("notification-mail-port", String.valueOf(tenantSink.port()));
            metadata.set("notification-mail-from", "data@energie.test");
            tenant.setMetadata(metadata);
            MailNotification mail = new MailNotification();
            mail.setTo("astreinte@energie.test");
            mail.setSubject("Forecasts failed");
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
            assertThat(read[0]).isEqualTo("Forecasts failed");
            assertThat(read[1]).contains("event: workflow_run.failed").contains("run_id: wr-7");
        }
    }
}
