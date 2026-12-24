package graal.systems.system.domain.notifications;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpServer;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.system.TeamsNotification;
import graal.systems.system.adapter.SecretRepositoryAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Teams channel (lot L5, 2026-10-21): the card goes to the URL of the tenant's secret, and the URL (its path
 * is the secret) appears in NO log, neither on success nor on failure.
 */
class TeamsNotificationProcessorTest {

    private static final String TOKEN = "S3CR3T-TOKEN-0123456789";

    private HttpServer server;
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private int status = 200;
    private ListAppender<ILoggingEvent> logs;
    private Logger logger;

    @BeforeEach
    void setUp() throws Exception {
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.createContext("/", exchange -> {
            this.paths.add(exchange.getRequestURI().toString());
            this.bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(this.status, -1);
            exchange.close();
        });
        this.server.start();
        this.logger = (Logger) LoggerFactory.getLogger(TeamsNotificationProcessor.class);
        this.logs = new ListAppender<>();
        this.logs.start();
        this.logger.addAppender(this.logs);
    }

    @AfterEach
    void tearDown() {
        this.server.stop(0);
        this.logger.detachAppender(this.logs);
    }

    private String url() {
        return "http://127.0.0.1:" + this.server.getAddress().getPort() + "/webhook/" + TOKEN + "?sig=" + TOKEN;
    }

    private TeamsNotificationProcessor processor(String secretValue, boolean allowPrivate) {
        SecretRepositoryAdapter secrets = Mockito.mock(SecretRepositoryAdapter.class);
        Secret secret = new Secret();
        secret.setId("sec-1");
        secret.setData("stored");
        Mockito.when(secrets.findSecretById(ArgumentMatchers.any(), ArgumentMatchers.eq("sec-1"))).thenReturn(Mono.just(secret));
        TenantSecretStore store = Mockito.mock(TenantSecretStore.class);
        Mockito.when(store.open(ArgumentMatchers.any(), ArgumentMatchers.eq("secret/sec-1"), ArgumentMatchers.eq("stored"))).thenReturn(secretValue);
        graal.systems.system.adapter.SecretStoreRepositoryAdapter none = Mockito.mock(graal.systems.system.adapter.SecretStoreRepositoryAdapter.class);
        Mockito.when(none.findByTenant(ArgumentMatchers.any())).thenReturn(Mono.empty());
        graal.systems.system.domain.TenantSecretValues values = new graal.systems.system.domain.TenantSecretValues(
                store, none, java.util.List.of(), java.time.Duration.ofSeconds(5));
        return new TeamsNotificationProcessor(secrets, values, allowPrivate, "https://app.test");
    }

    private static TeamsNotification teams() {
        TeamsNotification t = new TeamsNotification();
        t.setSecret("sec-1");
        t.setTitle("Alert nightly");
        return t;
    }

    private static Map<String, Object> payload() {
        return Map.of("event", "sla.late", "tenant_id", "t1", "project_id", "p1", "job_id", "j1", "status", "late",
                "detail", "last success 7200 s ago", "url", "https://app.test/jobs/j1");
    }

    private void assertNoLeak() {
        for (ILoggingEvent e : this.logs.list) {
            assertThat(e.getFormattedMessage()).doesNotContain(TOKEN).doesNotContain("/webhook/").doesNotContain("sig=");
            assertThat(String.valueOf(e.getThrowableProxy())).doesNotContain(TOKEN);
        }
    }

    @Test
    @DisplayName("success: the adaptive card is sent to the URL of the secret, nothing of the URL in the logs")
    void sends() {
        Tenant tenant = new Tenant();
        tenant.setId("t1");
        processor(this.url(), true).onAlert(teams(), tenant, payload());
        assertThat(this.paths).hasSize(1);
        assertThat(this.paths.get(0)).contains("/webhook/" + TOKEN);
        assertThat(this.bodies.get(0)).contains("AdaptiveCard").contains("Alert nightly").contains("last success 7200 s ago")
                .doesNotContain(TOKEN);
        assertThat(this.logs.list).isNotEmpty();
        assertNoLeak();
    }

    @Test
    @DisplayName("the URL may be stored base64-encoded in the secret")
    void base64Secret() {
        Tenant tenant = new Tenant();
        tenant.setId("t1");
        String b64 = Base64.getEncoder().encodeToString(this.url().getBytes(StandardCharsets.UTF_8));
        processor(b64, true).onAlert(teams(), tenant, payload());
        assertThat(this.paths).hasSize(1);
        assertNoLeak();
    }

    @Test
    @DisplayName("HTTP or network failure: log without the URL or the exception message")
    void failureDoesNotLeak() {
        Tenant tenant = new Tenant();
        tenant.setId("t1");
        this.status = 500;
        processor(this.url(), true).onAlert(teams(), tenant, payload());
        assertNoLeak();
        this.logs.list.clear();
        String dead = "http://127.0.0.1:1/webhook/" + TOKEN + "?sig=" + TOKEN;
        processor(dead, true).onAlert(teams(), tenant, payload());
        assertThat(this.logs.list).isNotEmpty();
        assertNoLeak();
    }

    @Test
    @DisplayName("without allow-private-networks, a local address and http are refused: nothing is posted")
    void privateAddressRefused() {
        Tenant tenant = new Tenant();
        tenant.setId("t1");
        processor(this.url(), false).onAlert(teams(), tenant, payload());
        assertThat(this.paths).isEmpty();
        assertNoLeak();
    }

    @Test
    @DisplayName("the card contains no secret, only the content of the alert")
    void cardHasNoSecret() throws Exception {
        String json = tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(TeamsNotificationProcessor.card(teams(), payload()));
        assertThat(json).contains("Action.OpenUrl").doesNotContain("sec-1").doesNotContain(TOKEN);
    }
}
