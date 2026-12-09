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
 * Le webhook d'une notification est choisi par l'auteur du job et appelé depuis graal-api : il ne
 * doit pas pouvoir viser le réseau du cluster (SSRF, constaté le 2026-10-02 : aucune garde, aucun
 * délai, redirections suivies, en-têtes du destinataire recopiés dans le journal d'erreur).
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
    @DisplayName("adresses internes refusées : boucle locale, RFC 1918, lien local (métadonnées 169.254.169.254), CGNAT, ULA, IPv4 mappée")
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
    @DisplayName("la garde est à la résolution : un NOM qui se résout vers une adresse interne est refusé")
    void resolverRefusesNamesThatResolveInternally() {
        assertThatThrownBy(() -> WebhookDestinations.resolver(false).resolve("localhost")).isInstanceOf(UnknownHostException.class);
    }

    @Test
    @DisplayName("schéma autre que http(s), URL sans hôte ou avec identifiant : refusés")
    void urlShape() {
        assertThatThrownBy(() -> WebhookDestinations.check("file:///etc/passwd")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WebhookDestinations.check("gopher://exemple.fr/")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WebhookDestinations.check("https://user:pass@exemple.fr/")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WebhookDestinations.check(null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(WebhookDestinations.check("https://hooks.exemple.fr/x?y=1").getHost()).isEqualTo("hooks.exemple.fr");
    }

    @Test
    @DisplayName("bout en bout : un webhook vers un service local n'est PAS appelé ; il l'est avec allow-private-networks")
    void endToEnd() {
        WebHookNotification hook = new WebHookNotification();
        hook.setUrl("http://localhost:" + this.server.getAddress().getPort() + "/hook");
        hook.setMethod("POST");
        hook.setHeaders(Map.of("Authorization", "Bearer jeton-du-destinataire"));
        WebHookNotificationProcessor processor = new WebHookNotificationProcessor();
        ReflectionTestUtils.setField(processor, "detached", false); // envoi détaché depuis le 2026-10-19
        io.micrometer.core.instrument.simple.SimpleMeterRegistry registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        processor.setMeterRegistry(registry);

        processor.onFailure(hook, tenant(), job(), run());
        assertThat(this.hits).as("refusé par défaut").hasValue(0);

        ReflectionTestUtils.setField(processor, "allowPrivateNetworks", true);
        processor.onFailure(hook, tenant(), job(), run());
        assertThat(this.hits).as("permis en connaissance de cause").hasValue(1);
        assertThat(hook.toString()).doesNotContain("jeton-du-destinataire");
        // graal.notifications.deliveries : le refus (avalé, journalisé, comme avant) se compte enfin.
        assertThat(registry.get("graal.notifications.deliveries").tag("channel", "webhook").tag("event", "failure")
                .tag("outcome", "failed").counter().count()).isEqualTo(1);
        assertThat(registry.get("graal.notifications.deliveries").tag("channel", "webhook").tag("event", "failure")
                .tag("outcome", "sent").counter().count()).isEqualTo(1);
    }

    @Test
    @DisplayName("HttpClient 5 : une adresse LITTÉRALE interne (127.0.0.1) passe aussi par le résolveur gardé")
    void literalAddressGoesThroughTheGuard() {
        WebHookNotification hook = new WebHookNotification();
        hook.setUrl("http://127.0.0.1:" + this.server.getAddress().getPort() + "/hook");
        hook.setMethod("PUT");
        WebHookNotificationProcessor processor = new WebHookNotificationProcessor();
        ReflectionTestUtils.setField(processor, "detached", false); // envoi détaché depuis le 2026-10-19

        processor.onSuccess(hook, tenant(), job(), run());
        assertThat(this.hits).as("littéral interne refusé par défaut").hasValue(0);

        ReflectionTestUtils.setField(processor, "allowPrivateNetworks", true);
        processor.onSuccess(hook, tenant(), job(), run());
        assertThat(this.hits).as("permis en connaissance de cause").hasValue(1);
    }

    // L'alerte porte désormais son contenu (AlertPayload, 2026-10-10) : de vrais objets, plus des null.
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
