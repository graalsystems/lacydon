// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain.notifications;

import com.sun.net.httpserver.HttpServer;
import graal.systems.system.WebHookNotification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A notification's webhook is chosen by the job's author and called from graal-api: it must
 * not be able to target the cluster network (SSRF, observed on 2026-10-02: no guard, no
 * timeout, redirects followed, the recipient's headers copied into the error log).
 */
class WebhookDestinationsTest {

    private HttpServer server;
    private final AtomicInteger hits = new AtomicInteger();

    @BeforeEach
    void start() throws Exception {
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        this.server.createContext("/", exchange -> {
            this.hits.incrementAndGet();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        this.server.start();
    }

    @AfterEach
    void stop() {
        this.server.stop(0);
    }

    @Test
    @DisplayName("internal addresses refused: loopback, RFC 1918, link-local (metadata 169.254.169.254), CGNAT, ULA, mapped IPv4")
    void internalAddresses() throws Exception {
        for (String internal : new String[]{"127.0.0.1", "10.43.0.1", "172.16.5.4", "192.168.1.1", "169.254.169.254",
                "100.64.0.1", "0.0.0.0", "::1", "fd00::1", "fe80::1", "::ffff:10.0.0.1"}) {
            assertThat(WebhookDestinations.isInternal(InetAddress.getByName(internal))).as(internal).isTrue();
        }
        for (String external : new String[]{"1.1.1.1", "93.184.216.34", "2606:4700:4700::1111", "100.128.0.1", "172.32.0.1"}) {
            assertThat(WebhookDestinations.isInternal(InetAddress.getByName(external))).as(external).isFalse();
        }
    }

    @Test
    @DisplayName("the guard is at resolution: a NAME that resolves to an internal address is refused")
    void resolverRefusesNamesThatResolveInternally() {
        assertThatThrownBy(() -> WebhookDestinations.resolver(false).resolve("localhost")).isInstanceOf(UnknownHostException.class);
    }

    @Test
    @DisplayName("scheme other than http(s), URL without a host or with credentials: refused")
    void urlShape() {
        assertThatThrownBy(() -> WebhookDestinations.check("file:///etc/passwd")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WebhookDestinations.check("gopher://example.fr/")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WebhookDestinations.check("https://user:pass@example.fr/")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WebhookDestinations.check(null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(WebhookDestinations.check("https://hooks.example.fr/x?y=1").getHost()).isEqualTo("hooks.example.fr");
    }

    @Test
    @DisplayName("end to end: a webhook to a local service is NOT called; it is with allow-private-networks")
    void endToEnd() {
        WebHookNotification hook = new WebHookNotification();
        hook.setUrl("http://localhost:" + this.server.getAddress().getPort() + "/hook");
        hook.setMethod("POST");
        hook.setHeaders(Map.of("Authorization", "Bearer recipient-token"));
        WebHookNotificationProcessor processor = new WebHookNotificationProcessor();
        ReflectionTestUtils.setField(processor, "detached", false); // sending detached since 2026-10-19
        io.micrometer.core.instrument.simple.SimpleMeterRegistry registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        processor.setMeterRegistry(registry);

        processor.onFailure(hook, tenant(), job(), run());
        assertThat(this.hits).as("refused by default").hasValue(0);

        ReflectionTestUtils.setField(processor, "allowPrivateNetworks", true);
        processor.onFailure(hook, tenant(), job(), run());
        assertThat(this.hits).as("allowed knowingly").hasValue(1);
        assertThat(hook.toString()).doesNotContain("recipient-token");
        // graal.notifications.deliveries: the refusal (swallowed, logged, as before) is finally counted.
        assertThat(registry.get("graal.notifications.deliveries").tag("channel", "webhook").tag("event", "failure")
                .tag("outcome", "failed").counter().count()).isEqualTo(1);
        assertThat(registry.get("graal.notifications.deliveries").tag("channel", "webhook").tag("event", "failure")
                .tag("outcome", "sent").counter().count()).isEqualTo(1);
    }

    @Test
    @DisplayName("HttpClient 5: an internal LITERAL address (127.0.0.1) also goes through the guarded resolver")
    void literalAddressGoesThroughTheGuard() {
        WebHookNotification hook = new WebHookNotification();
        hook.setUrl("http://127.0.0.1:" + this.server.getAddress().getPort() + "/hook");
        hook.setMethod("PUT");
        WebHookNotificationProcessor processor = new WebHookNotificationProcessor();
        ReflectionTestUtils.setField(processor, "detached", false); // sending detached since 2026-10-19

        processor.onSuccess(hook, tenant(), job(), run());
        assertThat(this.hits).as("internal literal refused by default").hasValue(0);

        ReflectionTestUtils.setField(processor, "allowPrivateNetworks", true);
        processor.onSuccess(hook, tenant(), job(), run());
        assertThat(this.hits).as("allowed knowingly").hasValue(1);
    }

    // The alert now carries its content (AlertPayload, 2026-10-10): real objects, no more nulls.
    private static graal.systems.core.Tenant tenant() {
        graal.systems.core.Tenant tenant = new graal.systems.core.Tenant();
        tenant.setId("t");
        return tenant;
    }

    private static graal.systems.system.Job job() {
        graal.systems.system.Job job = new graal.systems.system.Job();
        job.setId("j");
        return job;
    }

    private static graal.systems.system.JobRun run() {
        graal.systems.system.JobRun run = new graal.systems.system.JobRun();
        run.setId("r");
        return run;
    }
}
