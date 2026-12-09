// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain.notifications;

import com.sun.net.httpserver.HttpServer;
import graal.systems.core.Tenant;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.LogEntry;
import graal.systems.system.NotificationDelivery;
import graal.systems.system.PagedLogs;
import graal.systems.system.WebHookNotification;
import graal.systems.system.port.LoggingManagerInputPort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;

/**
 * L'envoi d'une alerte par webhook (chantier P2, 2026-10-19) contre un vrai serveur HTTP local :
 * signature {@code X-Graal-Signature: t=…,v1=…} vérifiable avec le secret, 3 reprises sur 5xx et délai
 * dépassé, aucune sur 4xx ni sur destination refusée, une ligne d'historique par alerte, fin du journal
 * seulement sur option.
 */
class WebhookDeliveryTest {

    /** Secret FACTICE de test. */
    private static final String SECRET = "secret-de-test-factice-0000000000000000000000000000000000000000";
    private static final Pattern SIGNATURE = Pattern.compile("t=(\\d+),v1=([0-9a-f]{64})");

    record Received(String signature, String delivery, String body) {
    }

    private HttpServer server;
    private final List<Received> received = new CopyOnWriteArrayList<>();
    /** Les statuts à rendre, dans l'ordre ; vide : 204. Un statut négatif : attendre 600 ms puis 204. */
    private final Deque<Integer> statuses = new ArrayDeque<>();
    private final List<NotificationDelivery> recorded = new CopyOnWriteArrayList<>();
    private WebHookNotificationProcessor processor;
    private final Tenant tenant = new Tenant();

    @BeforeEach
    void start() throws Exception {
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        this.server.createContext("/alerte", exchange -> {
            this.received.add(new Received(exchange.getRequestHeaders().getFirst(WebhookSignature.HEADER),
                    exchange.getRequestHeaders().getFirst(WebhookSignature.DELIVERY_HEADER),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            Integer status;
            synchronized (this.statuses) {
                status = this.statuses.poll();
            }
            if (status != null && status < 0) {
                try {
                    Thread.sleep(600);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                status = 204;
            }
            exchange.sendResponseHeaders(status == null ? 204 : status, -1);
            exchange.close();
        });
        this.server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        this.server.start();
        this.tenant.setId("energie-demo");

        NotificationSecrets secrets = Mockito.mock(NotificationSecrets.class);
        Mockito.when(secrets.open(any(), eq("n-1"))).thenReturn(Mono.just(SECRET));
        Mockito.when(secrets.open(any(), isNull())).thenReturn(Mono.empty());
        NotificationDeliveryHistory deliveries = Mockito.mock(NotificationDeliveryHistory.class);
        Mockito.when(deliveries.record(any(), any())).thenAnswer(inv -> {
            this.recorded.add(inv.getArgument(1));
            return Mono.empty();
        });
        this.processor = new WebHookNotificationProcessor();
        ReflectionTestUtils.setField(this.processor, "allowPrivateNetworks", true);
        ReflectionTestUtils.setField(this.processor, "console", "https://app.graal.test");
        ReflectionTestUtils.setField(this.processor, "backoff", Duration.ofMillis(10));
        ReflectionTestUtils.setField(this.processor, "timeout", Duration.ofMillis(300));
        ReflectionTestUtils.setField(this.processor, "detached", false);
        this.processor.setSecrets(secrets);
        this.processor.setDeliveries(deliveries);
    }

    @AfterEach
    void stop() {
        this.server.stop(0);
    }

    private WebHookNotification hook(String id) {
        WebHookNotification hook = new WebHookNotification();
        hook.setId(id);
        hook.setUrl("http://127.0.0.1:" + this.server.getAddress().getPort() + "/alerte?jeton=ne-doit-pas-apparaitre");
        hook.setMethod("POST");
        // Un en-tête qui tente d'usurper la signature : remplacé par la vraie.
        hook.setHeaders(Map.of(WebhookSignature.HEADER, "t=1,v1=00"));
        return hook;
    }

    private Job job() {
        Job job = new Job();
        job.setId("job-1");
        job.setName("ingestion");
        job.setProjectId("p-1");
        return job;
    }

    private JobRun run() {
        JobRun run = new JobRun();
        run.setId("run-42");
        run.setStatus("failed");
        return run;
    }

    private void statuses(Integer... values) {
        synchronized (this.statuses) {
            this.statuses.addAll(List.of(values));
        }
    }

    @Test
    @DisplayName("signée : t=<epoch>,v1=HMAC-SHA256(secret, t.corps), vérifiable par le destinataire ; X-Graal-Delivery ; lien vers le run ; pas de fin de journal par défaut")
    void signed() throws Exception {
        this.processor.onFailure(hook("n-1"), this.tenant, job(), run());

        assertThat(this.received).hasSize(1);
        Received r = this.received.get(0);
        Matcher m = SIGNATURE.matcher(r.signature());
        assertThat(m.matches()).as(r.signature()).isTrue();
        long t = Long.parseLong(m.group(1));
        assertThat(Math.abs(Instant.now().getEpochSecond() - t)).isLessThan(60);
        assertThat(m.group(2)).isEqualTo(WebhookSignature.hmac(SECRET, t, r.body().getBytes(StandardCharsets.UTF_8)));
        assertThat(m.group(2)).isNotEqualTo(WebhookSignature.hmac("un-autre-secret", t, r.body().getBytes(StandardCharsets.UTF_8)));
        assertThat(r.delivery()).isNotBlank();
        JsonNode body = JsonMapper.builder().build().readTree(r.body());
        assertThat(body.get("url").asString()).isEqualTo("https://app.graal.test/energie-demo/projects/p-1/jobs/job-1/runs/run-42");
        assertThat(body.has("log_tail")).isFalse();

        assertThat(this.recorded).hasSize(1);
        NotificationDelivery d = this.recorded.get(0);
        assertThat(d.getOutcome()).isEqualTo(NotificationDelivery.DELIVERED);
        assertThat(d.getAttempts()).isEqualTo(1);
        assertThat(d.getStatusCode()).isEqualTo(204);
        assertThat(d.getSourceKind()).isEqualTo("job");
        assertThat(d.getSourceId()).isEqualTo("job-1");
        assertThat(d.getRunId()).isEqualTo("run-42");
        assertThat(d.getNotificationId()).isEqualTo("n-1");
        assertThat(d.getEvent()).isEqualTo("run.failed");
        assertThat(d.getId()).isEqualTo(r.delivery());
        assertThat(d.getDestination()).doesNotContain("jeton").endsWith("/alerte");
    }

    @Test
    @DisplayName("sans secret (notification d'avant le 2026-10-19) : envoyée sans signature, l'en-tête usurpé retiré")
    void unsignedLegacy() {
        this.processor.onSuccess(hook(null), this.tenant, job(), run());
        assertThat(this.received).hasSize(1);
        assertThat(this.received.get(0).signature()).isNull();
    }

    @Test
    @DisplayName("5xx puis 2xx : reprise, délivrée au 3e essai, même X-Graal-Delivery, signature recalculée")
    void retriedOnServerError() {
        statuses(503, 502);
        this.processor.onFailure(hook("n-1"), this.tenant, job(), run());
        assertThat(this.received).hasSize(3);
        assertThat(this.received).extracting(Received::delivery).containsOnly(this.received.get(0).delivery());
        assertThat(this.recorded.get(0).getOutcome()).isEqualTo(NotificationDelivery.DELIVERED);
        assertThat(this.recorded.get(0).getAttempts()).isEqualTo(3);
    }

    @Test
    @DisplayName("5xx persistant : 1 essai + 3 reprises, puis échec noté avec le dernier statut")
    void giveUpAfterThreeRetries() {
        statuses(500, 500, 500, 500, 500);
        this.processor.onFailure(hook("n-1"), this.tenant, job(), run());
        assertThat(this.received).hasSize(4);
        NotificationDelivery d = this.recorded.get(0);
        assertThat(d.getOutcome()).isEqualTo(NotificationDelivery.FAILED);
        assertThat(d.getAttempts()).isEqualTo(4);
        assertThat(d.getStatusCode()).isEqualTo(500);
    }

    @Test
    @DisplayName("4xx : jamais repris")
    void neverRetriedOnClientError() {
        statuses(410);
        this.processor.onFailure(hook("n-1"), this.tenant, job(), run());
        assertThat(this.received).hasSize(1);
        assertThat(this.recorded.get(0).getOutcome()).isEqualTo(NotificationDelivery.FAILED);
        assertThat(this.recorded.get(0).getStatusCode()).isEqualTo(410);
        assertThat(this.recorded.get(0).getAttempts()).isEqualTo(1);
    }

    @Test
    @DisplayName("délai dépassé : repris, délivré à l'essai suivant")
    void retriedOnTimeout() {
        statuses(-1);
        this.processor.onFailure(hook("n-1"), this.tenant, job(), run());
        assertThat(this.recorded.get(0).getOutcome()).isEqualTo(NotificationDelivery.DELIVERED);
        assertThat(this.recorded.get(0).getAttempts()).isEqualTo(2);
    }

    @Test
    @DisplayName("destination interne refusée : bloquée, jamais reprise, rien n'arrive")
    void blocked() {
        ReflectionTestUtils.setField(this.processor, "allowPrivateNetworks", false);
        this.processor.onFailure(hook("n-1"), this.tenant, job(), run());
        assertThat(this.received).isEmpty();
        assertThat(this.recorded.get(0).getOutcome()).isEqualTo(NotificationDelivery.BLOCKED);
        assertThat(this.recorded.get(0).getAttempts()).isEqualTo(1);
    }

    @Test
    @DisplayName("include_log_tail : la fin du journal (30 lignes au plus) accompagne l'alerte d'échec ; jamais celle de succès")
    void logTailOnlyOnOption() throws Exception {
        LoggingManagerInputPort logs = Mockito.mock(LoggingManagerInputPort.class);
        PagedLogs paged = new PagedLogs();
        List<LogEntry> entries = new java.util.ArrayList<>();
        for (int i = 0; i < 40; i++) {
            LogEntry e = new LogEntry();
            e.setAt(Instant.parse("2026-10-19T12:00:00Z").plusSeconds(i));
            e.setMessage("ligne " + i);
            entries.add(e);
        }
        paged.setLogs(entries);
        Mockito.when(logs.getLogs(any(), any(Job.class), any(JobRun.class), isNull())).thenReturn(Mono.just(paged));
        this.processor.setLogs(logs);
        WebHookNotification hook = hook("n-1");
        hook.setIncludeLogTail(true);

        this.processor.onFailure(hook, this.tenant, job(), run());
        this.processor.onSuccess(hook, this.tenant, job(), run());

        JsonNode failure = JsonMapper.builder().build().readTree(this.received.get(0).body());
        String tail = failure.get("log_tail").asString();
        assertThat(tail).startsWith("ligne 10").endsWith("ligne 39");
        assertThat(tail.split("\n")).hasSize(30);
        assertThat(JsonMapper.builder().build().readTree(this.received.get(1).body()).has("log_tail")).isFalse();
    }
}
