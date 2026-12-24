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
 * Sending an alert by webhook (workstream P2, 2026-10-19) against a real local HTTP server:
 * {@code X-Graal-Signature: t=…,v1=…} signature verifiable with the secret, 3 retries on 5xx and timeout,
 * none on 4xx or on a refused destination, one history row per alert, end of the log
 * only as an option.
 */
class WebhookDeliveryTest {

    /** DUMMY test secret. */
    private static final String SECRET = "test-secret-dummy-0000000000000000000000000000000000000000";
    private static final Pattern SIGNATURE = Pattern.compile("t=(\\d+),v1=([0-9a-f]{64})");

    record Received(String signature, String delivery, String body) {
    }

    private HttpServer server;
    private final List<Received> received = new CopyOnWriteArrayList<>();
    /** The statuses to return, in order; empty: 204. A negative status: wait 600 ms then 204. */
    private final Deque<Integer> statuses = new ArrayDeque<>();
    private final List<NotificationDelivery> recorded = new CopyOnWriteArrayList<>();
    private WebHookNotificationProcessor processor;
    private final Tenant tenant = new Tenant();

    @BeforeEach
    void start() throws Exception {
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        this.server.createContext("/alert", exchange -> {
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
        hook.setUrl("http://127.0.0.1:" + this.server.getAddress().getPort() + "/alert?token=must-not-appear");
        hook.setMethod("POST");
        // A header that tries to usurp the signature: replaced by the real one.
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
    @DisplayName("signed: t=<epoch>,v1=HMAC-SHA256(secret, t.body), verifiable by the recipient; X-Graal-Delivery; link to the run; no log tail by default")
    void signed() throws Exception {
        this.processor.onFailure(hook("n-1"), this.tenant, job(), run());

        assertThat(this.received).hasSize(1);
        Received r = this.received.get(0);
        Matcher m = SIGNATURE.matcher(r.signature());
        assertThat(m.matches()).as(r.signature()).isTrue();
        long t = Long.parseLong(m.group(1));
        assertThat(Math.abs(Instant.now().getEpochSecond() - t)).isLessThan(60);
        assertThat(m.group(2)).isEqualTo(WebhookSignature.hmac(SECRET, t, r.body().getBytes(StandardCharsets.UTF_8)));
        assertThat(m.group(2)).isNotEqualTo(WebhookSignature.hmac("another-secret", t, r.body().getBytes(StandardCharsets.UTF_8)));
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
        assertThat(d.getDestination()).doesNotContain("token").endsWith("/alert");
    }

    @Test
    @DisplayName("without a secret (notification from before 2026-10-19): sent without a signature, the spoofed header removed")
    void unsignedLegacy() {
        this.processor.onSuccess(hook(null), this.tenant, job(), run());
        assertThat(this.received).hasSize(1);
        assertThat(this.received.get(0).signature()).isNull();
    }

    @Test
    @DisplayName("5xx then 2xx: retried, delivered on the 3rd attempt, same X-Graal-Delivery, signature recomputed")
    void retriedOnServerError() {
        statuses(503, 502);
        this.processor.onFailure(hook("n-1"), this.tenant, job(), run());
        assertThat(this.received).hasSize(3);
        assertThat(this.received).extracting(Received::delivery).containsOnly(this.received.get(0).delivery());
        assertThat(this.recorded.get(0).getOutcome()).isEqualTo(NotificationDelivery.DELIVERED);
        assertThat(this.recorded.get(0).getAttempts()).isEqualTo(3);
    }

    @Test
    @DisplayName("persistent 5xx: 1 attempt + 3 retries, then failure recorded with the last status")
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
    @DisplayName("4xx: never retried")
    void neverRetriedOnClientError() {
        statuses(410);
        this.processor.onFailure(hook("n-1"), this.tenant, job(), run());
        assertThat(this.received).hasSize(1);
        assertThat(this.recorded.get(0).getOutcome()).isEqualTo(NotificationDelivery.FAILED);
        assertThat(this.recorded.get(0).getStatusCode()).isEqualTo(410);
        assertThat(this.recorded.get(0).getAttempts()).isEqualTo(1);
    }

    @Test
    @DisplayName("timeout exceeded: retried, delivered on the next attempt")
    void retriedOnTimeout() {
        statuses(-1);
        this.processor.onFailure(hook("n-1"), this.tenant, job(), run());
        assertThat(this.recorded.get(0).getOutcome()).isEqualTo(NotificationDelivery.DELIVERED);
        assertThat(this.recorded.get(0).getAttempts()).isEqualTo(2);
    }

    @Test
    @DisplayName("internal destination refused: blocked, never retried, nothing arrives")
    void blocked() {
        ReflectionTestUtils.setField(this.processor, "allowPrivateNetworks", false);
        this.processor.onFailure(hook("n-1"), this.tenant, job(), run());
        assertThat(this.received).isEmpty();
        assertThat(this.recorded.get(0).getOutcome()).isEqualTo(NotificationDelivery.BLOCKED);
        assertThat(this.recorded.get(0).getAttempts()).isEqualTo(1);
    }

    @Test
    @DisplayName("include_log_tail: the end of the log (30 lines at most) accompanies the failure alert; never the success one")
    void logTailOnlyOnOption() throws Exception {
        LoggingManagerInputPort logs = Mockito.mock(LoggingManagerInputPort.class);
        PagedLogs paged = new PagedLogs();
        List<LogEntry> entries = new java.util.ArrayList<>();
        for (int i = 0; i < 40; i++) {
            LogEntry e = new LogEntry();
            e.setAt(Instant.parse("2026-10-19T12:00:00Z").plusSeconds(i));
            e.setMessage("row " + i);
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
        assertThat(tail).startsWith("row 10").endsWith("row 39");
        assertThat(tail.split("\n")).hasSize(30);
        assertThat(JsonMapper.builder().build().readTree(this.received.get(1).body()).has("log_tail")).isFalse();
    }
}
