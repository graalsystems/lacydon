// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain.notifications;

import com.sun.net.httpserver.HttpServer;
import graal.systems.core.Tenant;
import graal.systems.system.EventHubNotification;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.WebHookNotification;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Les alertes de run par webhook et par Event Hub (registre F3.10, 2026-10-10). Un webhook partait
 * SANS corps : le destinataire apprenait qu'« il s'est passé quelque chose ». Désormais il reçoit
 * l'alerte en JSON (run, job ou workflow, statut, lien), et {@code X-Graal-Event}.
 */
class RunAlertWebhookTest {

    record Received(String method, String event, String contentType, String body) {
    }

    @Test
    @DisplayName("POST : l'alerte d'échec d'un job arrive en JSON, avec X-Graal-Event ; celle d'un workflow aussi ; GET n'a pas de corps")
    void webhookCarriesTheAlert() throws Exception {
        List<Received> received = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/alerte", exchange -> {
            received.add(new Received(exchange.getRequestMethod(), exchange.getRequestHeaders().getFirst("X-Graal-Event"),
                    exchange.getRequestHeaders().getFirst("Content-Type"),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        try {
            WebHookNotificationProcessor processor = new WebHookNotificationProcessor();
            ReflectionTestUtils.setField(processor, "allowPrivateNetworks", true);
            ReflectionTestUtils.setField(processor, "console", "https://app.graal.test");
            ReflectionTestUtils.setField(processor, "detached", false); // l'envoi est détaché depuis le 2026-10-19
            Tenant tenant = new Tenant();
            tenant.setId("energie-demo");
            Job job = new Job();
            job.setId("job-1");
            job.setName("ingestion");
            job.setProjectId("p-1");
            JobRun run = new JobRun();
            run.setId("run-42");
            run.setStatus("failed");
            WebHookNotification hook = new WebHookNotification();
            hook.setUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/alerte");
            hook.setMethod("POST");
            hook.setHeaders(Map.of("Authorization", "Bearer jeton-du-destinataire"));

            processor.onFailure(hook, tenant, job, run);
            Workflow workflow = new Workflow();
            workflow.setId("wf-1");
            workflow.setProjectId("p-1");
            WorkflowRun wr = new WorkflowRun();
            wr.setId("wr-1");
            wr.setStatus("complete");
            processor.onSuccess(hook, tenant, workflow, wr);
            WebHookNotification get = new WebHookNotification();
            get.setUrl(hook.getUrl());
            get.setMethod("GET");
            processor.onStart(get, tenant, job, run);

            assertThat(received).hasSize(3);
            JsonNode body = JsonMapper.builder().build().readTree(received.get(0).body());
            assertThat(received.get(0).event()).isEqualTo("run.failed");
            assertThat(received.get(0).contentType()).startsWith("application/json");
            assertThat(body.get("run_id").asString()).isEqualTo("run-42");
            assertThat(body.get("job_id").asString()).isEqualTo("job-1");
            assertThat(body.get("status").asString()).isEqualTo("failed");
            assertThat(body.get("url").asString()).isEqualTo("https://app.graal.test/energie-demo/projects/p-1/jobs/job-1/runs/run-42");
            assertThat(received.get(1).event()).isEqualTo("workflow_run.complete");
            assertThat(received.get(1).body()).contains("\"workflow_id\":\"wf-1\"");
            assertThat(received.get(2).method()).isEqualTo("GET");
            assertThat(received.get(2).body()).isEmpty();
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("Event Hub : l'URL des messages et le jeton SAS se tirent de la chaîne de connexion ; une chaîne incomplète est refusée")
    void eventHubSas() {
        Map<String, String> parts = EventHubNotificationProcessor.parse(
                "Endpoint=sb://graal-demo.servicebus.windows.net/;SharedAccessKeyName=send;SharedAccessKey=c2VjcmV0;EntityPath=alertes");
        URI url = EventHubNotificationProcessor.messages(parts);
        assertThat(url).hasToString("https://graal-demo.servicebus.windows.net/alertes/messages");
        String sas = EventHubNotificationProcessor.sas(url, "send", "c2VjcmV0", Instant.parse("2026-10-10T12:00:00Z"));
        assertThat(sas).startsWith("SharedAccessSignature sr=https%3A%2F%2Fgraal-demo.servicebus.windows.net%2Falertes%2Fmessages&sig=")
                .endsWith("&se=" + (Instant.parse("2026-10-10T12:00:00Z").getEpochSecond() + 3600) + "&skn=send");
        assertThat(sas).isEqualTo(EventHubNotificationProcessor.sas(url, "send", "c2VjcmV0", Instant.parse("2026-10-10T12:00:00Z")));
        assertThatThrownBy(() -> EventHubNotificationProcessor.messages(EventHubNotificationProcessor.parse("Endpoint=sb://x/")))
                .hasMessageContaining("incomplète");
        // Envoi vers une adresse interne : refusé par la garde des destinations, journalisé, sans exception.
        EventHubNotification hub = new EventHubNotification();
        hub.setConnectionString("Endpoint=sb://127.0.0.1/;SharedAccessKeyName=a;SharedAccessKey=b;EntityPath=c");
        new EventHubNotificationProcessor().send(hub, Map.of("event", "run.failed"));
    }
}
