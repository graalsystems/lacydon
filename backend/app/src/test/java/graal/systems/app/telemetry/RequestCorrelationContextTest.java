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
 * On the REAL graal-api (OpenTelemetry tracer included): one and the same id links the
 * {@code X-Request-Id} response header, the {@code traceId} of a 500 error body, the audit line
 * ({@code request_id}), the Netty access log and every structured log line of the request, which also
 * carries the tenant.
 */
class RequestCorrelationContextTest extends FullContextTest {

    static final MediaType PROJECT = MediaType.parseMediaType("application/vnd.graal.systems.v1.project+json");
    static final JsonMapper JSON = JsonMapper.builder().build();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    /** The JVM's log lines, encoded in ECS by Spring Boot's encoder (GRAAL_LOG_FORMAT=ecs). */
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

    /** All the text values of a field, at any depth (ECS nests or flattens). */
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
    @DisplayName("500: X-Request-Id = traceId of the body = request_id of the audit; the ECS line of the error carries trace and tenant")
    void aServerErrorCarriesItsReference() throws Exception {
        String marker = "trace-boom-" + UUID.randomUUID();
        String trigger = "c7_boom_" + UUID.randomUUID().toString().replace("-", "");
        // A failure that nothing classifies (neither a refusal nor a busy database): a trigger that raises, for THIS
        // project only.
        FullContext.sql("create function s_system." + trigger + "() returns trigger language plpgsql as $$ begin "
                        + "if new.name = '" + marker + "' then raise exception 'outage simulee'; end if; return new; end $$",
                "create trigger " + trigger + " before insert on s_system.project for each row execute function s_system." + trigger + "()");
        EntityExchangeResult<String> result;
        List<String> lines;
        try (EcsCapture capture = new EcsCapture()) {
            result = this.client.post().uri("/api/v1/projects")
                    .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                    .header("X-Tenant", FullContext.TENANT_A)
                    .header("X-Request-ID", "forge-" + marker)
                    .contentType(PROJECT).accept(MediaType.ALL)
                    .bodyValue(Map.of("name", marker, "description", "outage", "owner", "c7-user-a"))
                    .exchange().expectBody(String.class).returnResult();
            // The access log is written when the connection has finished responding: a short delay.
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

        assertThat(result.getStatus().value()).as("response: %s", result.getResponseBody()).isEqualTo(500);
        String requestId = result.getResponseHeaders().getFirst(RequestIdWebFilter.HEADER);
        // An active OpenTelemetry trace: 32 hexadecimal characters. The caller's header is NOT reused.
        assertThat(requestId).matches("[0-9a-f]{32}").doesNotContain("forge");
        JsonNode body = JSON.readTree(result.getResponseBody());
        assertThat(body.path("code").asString()).isEqualTo("UNKNOWN");
        assertThat(body.path("traceId").asString()).isEqualTo(requestId);

        // The audit keeps the same id; no line carries the one the caller proposed.
        assertThat(FullContext.queryString("select count(*) from s_iam.audit_action where request_id = '" + requestId + "' and http_status = 500"))
                .isEqualTo("1");
        assertThat(FullContext.queryString("select count(*) from s_iam.audit_action where request_id = 'forge-" + marker + "'"))
                .isEqualTo("0");

        // The Netty access log carries the id.
        assertThat(lines).anyMatch(line -> line.contains("request_id=" + requestId));

        // One valid JSON line per event; the error's line carries the trace AND the tenant.
        List<JsonNode> ofTheRequest = new ArrayList<>();
        for (String line : lines) {
            JsonNode json = JSON.readTree(line);
            assertThat(json.isObject()).as("ECS line: %s", line).isTrue();
            if (values(json, "traceId").contains(requestId)) {
                ofTheRequest.add(json);
            }
        }
        assertThat(ofTheRequest).as("ECS lines of the request among %s", lines).isNotEmpty();
        assertThat(ofTheRequest).anySatisfy(json -> {
            assertThat(values(json, "tenant_id")).containsExactly(FullContext.TENANT_A);
            assertThat(values(json, "principal_id")).containsExactly("c7-user-a");
            assertThat(values(json, "route")).containsExactly("/api/v1/projects");
            assertThat(json.path("log").path("level").asString()).isEqualTo("ERROR");
        });
        // GDPR: never the user name or the email in the context.
        assertThat(ofTheRequest).allSatisfy(json -> assertThat(json.toString()).doesNotContain("alice"));
    }

    @Test
    @DisplayName("401 of the security chain: the X-Request-Id header is set as well")
    void aRefusalOfTheSecurityChainCarriesTheHeader() {
        this.client.get().uri("/api/v1/projects")
                .header("X-Tenant", FullContext.TENANT_A)
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.UNAUTHORIZED)
                .expectHeader().value(RequestIdWebFilter.HEADER, id -> assertThat(id).matches("[0-9a-f]{32}"));
    }
}
