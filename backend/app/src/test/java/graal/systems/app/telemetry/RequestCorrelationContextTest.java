package graal.systems.app.telemetry;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import graal.systems.app.context.FullContext;
import graal.systems.app.context.FullContextTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.logging.logback.StructuredLogEncoder;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Sur le VRAI graal-api (traceur OpenTelemetry compris) : un même identifiant relie l'en-tête de réponse
 * {@code X-Request-Id}, le {@code traceId} du corps d'une erreur 500, la ligne d'audit ({@code request_id}),
 * le journal d'accès Netty et chaque ligne de journal structurée de la requête, qui porte aussi le locataire.
 */
class RequestCorrelationContextTest extends FullContextTest {

    static final MediaType PROJECT = MediaType.parseMediaType("application/vnd.graal.systems.v1.project+json");
    static final JsonMapper JSON = JsonMapper.builder().build();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    /** Les lignes de journal de la JVM, encodées en ECS par l'encodeur de Spring Boot (GRAAL_LOG_FORMAT=ecs). */
    static final class EcsCapture extends AppenderBase<ILoggingEvent> implements AutoCloseable {
        final List<String> lines = new CopyOnWriteArrayList<>();
        private final StructuredLogEncoder encoder = new StructuredLogEncoder();
        private final Logger root;

        EcsCapture() {
            LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
            this.encoder.setContext(context);
            this.encoder.setFormat("ecs");
            this.encoder.setCharset(StandardCharsets.UTF_8);
            this.encoder.start();
            setContext(context);
            setName("ecs-capture");
            start();
            this.root = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
            this.root.addAppender(this);
        }

        @Override
        protected void append(ILoggingEvent event) {
            this.lines.add(new String(this.encoder.encode(event), StandardCharsets.UTF_8));
        }

        @Override
        public void close() {
            this.root.detachAppender(this);
            stop();
        }
    }

    /** Toutes les valeurs textuelles d'un champ, à n'importe quelle profondeur (ECS imbrique ou aplatit). */
    static List<String> values(JsonNode node, String field) {
        List<String> found = new ArrayList<>();
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            if (entry.getKey().equals(field) && entry.getValue().isValueNode()) {
                found.add(entry.getValue().asString());
            } else if (entry.getValue().isObject()) {
                found.addAll(values(entry.getValue(), field));
            }
        }
        return found;
    }

    @Test
    @DisplayName("500 : X-Request-Id = traceId du corps = request_id de l'audit ; la ligne ECS de l'erreur porte trace et locataire")
    void aServerErrorCarriesItsReference() throws Exception {
        String marker = "trace-boom-" + UUID.randomUUID();
        String trigger = "c7_boom_" + UUID.randomUUID().toString().replace("-", "");
        // Une panne que rien ne classe (ni refus, ni base occupée) : un déclencheur qui lève, pour CE projet seul.
        FullContext.sql("create function s_system." + trigger + "() returns trigger language plpgsql as $$ begin "
                        + "if new.name = '" + marker + "' then raise exception 'panne simulee'; end if; return new; end $$",
                "create trigger " + trigger + " before insert on s_system.project for each row execute function s_system." + trigger + "()");
        EntityExchangeResult<String> result;
        List<String> lines;
        try (EcsCapture capture = new EcsCapture()) {
            result = this.client.post().uri("/api/v1/projects")
                    .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                    .header("X-Tenant", FullContext.TENANT_A)
                    .header("X-Request-ID", "forge-" + marker)
                    .contentType(PROJECT).accept(MediaType.ALL)
                    .bodyValue(Map.of("name", marker, "description", "panne", "owner", "c7-user-a"))
                    .exchange().expectBody(String.class).returnResult();
            // Le journal d'accès est écrit quand la connexion a fini de répondre : un court délai.
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            String header = result.getResponseHeaders().getFirst(RequestIdWebFilter.HEADER);
            while (System.nanoTime() < deadline && capture.lines.stream().noneMatch(l -> l.contains("request_id=" + header))) {
                Thread.sleep(20);
            }
            lines = List.copyOf(capture.lines);
        } finally {
            FullContext.sql("drop trigger if exists " + trigger + " on s_system.project",
                    "drop function if exists s_system." + trigger + "()");
        }

        assertThat(result.getStatus().value()).as("réponse : %s", result.getResponseBody()).isEqualTo(500);
        String requestId = result.getResponseHeaders().getFirst(RequestIdWebFilter.HEADER);
        // Une trace OpenTelemetry active : 32 caractères hexadécimaux. L'en-tête de l'appelant n'est PAS repris.
        assertThat(requestId).matches("[0-9a-f]{32}").doesNotContain("forge");
        JsonNode body = JSON.readTree(result.getResponseBody());
        assertThat(body.path("code").asString()).isEqualTo("UNKNOWN");
        assertThat(body.path("traceId").asString()).isEqualTo(requestId);

        // L'audit garde le même identifiant ; aucune ligne ne porte celui que l'appelant proposait.
        assertThat(FullContext.queryString("select count(*) from s_iam.audit_action where request_id = '" + requestId + "' and http_status = 500"))
                .isEqualTo("1");
        assertThat(FullContext.queryString("select count(*) from s_iam.audit_action where request_id = 'forge-" + marker + "'"))
                .isEqualTo("0");

        // Le journal d'accès Netty porte l'identifiant.
        assertThat(lines).anyMatch(line -> line.contains("request_id=" + requestId));

        // Une ligne JSON valide par événement ; celle de l'erreur porte la trace ET le locataire.
        List<JsonNode> ofTheRequest = new ArrayList<>();
        for (String line : lines) {
            JsonNode json = JSON.readTree(line);
            assertThat(json.isObject()).as("ligne ECS : %s", line).isTrue();
            if (values(json, "traceId").contains(requestId)) {
                ofTheRequest.add(json);
            }
        }
        assertThat(ofTheRequest).as("lignes ECS de la requête parmi %s", lines).isNotEmpty();
        assertThat(ofTheRequest).anySatisfy(json -> {
            assertThat(values(json, "tenant_id")).containsExactly(FullContext.TENANT_A);
            assertThat(values(json, "principal_id")).containsExactly("c7-user-a");
            assertThat(values(json, "route")).containsExactly("/api/v1/projects");
            assertThat(json.path("log").path("level").asString()).isEqualTo("ERROR");
        });
        // RGPD : jamais le nom d'utilisateur ni le courriel dans le contexte.
        assertThat(ofTheRequest).allSatisfy(json -> assertThat(json.toString()).doesNotContain("alice"));
    }

    @Test
    @DisplayName("401 de la chaîne de sécurité : l'en-tête X-Request-Id est posé lui aussi")
    void aRefusalOfTheSecurityChainCarriesTheHeader() {
        this.client.get().uri("/api/v1/projects")
                .header("X-Tenant", FullContext.TENANT_A)
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.UNAUTHORIZED)
                .expectHeader().value(RequestIdWebFilter.HEADER, id -> assertThat(id).matches("[0-9a-f]{32}"));
    }
}
