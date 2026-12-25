package graal.systems.system.lake;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.port.TenantManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.BodyExtractors;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.function.BiConsumer;

/**
 * {@code POST /api/v1/lake-decisions/{tenantId}/{datawarehouseId}/{allow,batch,rows,masks}} — the protocol of Trino's OPA
 * access control, called by the dedicated engine of a tenant and by nothing else (ADR 0133).
 *
 * <p>Refused (404) as soon as it arrives through the Ingress, recognized by its forwarding headers. No token: the engine
 * proves itself by the key it carries in the body, which is checked against the tenant and the warehouse of the path before
 * anything else is read there.</p>
 *
 * <p>Every success writes {@code result} explicitly, with a mapper of its own: an empty object in answer to the row filters
 * makes the engine return every row.</p>
 */
@Slf4j
class LakeDecisionHandler {

    static final String PREFIX = "/api/v1/lake-decisions";
    /** A table of a few thousand columns, or a listing of a few thousand tables. */
    static final int MAX_BODY = 4 * 1024 * 1024;
    /** Under the ten seconds the engine waits. */
    static final Duration PATIENCE = Duration.ofSeconds(8);

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private final LakeDecisions decisions;
    private final LakeEngineKeys keys;
    private final TenantManagerInputPort tenants;

    LakeDecisionHandler(LakeDecisions decisions, LakeEngineKeys keys, TenantManagerInputPort tenants) {
        this.decisions = decisions;
        this.keys = keys;
        this.tenants = tenants;
    }

    Mono<ServerResponse> decide(ServerRequest request) {
        HttpHeaders headers = request.headers().asHttpHeaders();
        if (headers.containsHeader("X-Real-IP") || headers.containsHeader("X-Forwarded-For") || headers.containsHeader("Forwarded")) {
            log.warn("Lake decisions: {} called THROUGH a relay (X-Real-IP / X-Forwarded-* headers) — refused", request.path());
            return status(HttpStatus.NOT_FOUND);
        }
        String tenantId = request.pathVariable("tenantId");
        String warehouseId = request.pathVariable("datawarehouseId");
        String kind = request.pathVariable("question");
        return DataBufferUtils.join(request.body(BodyExtractors.toDataBuffers()), MAX_BODY)
                .map(LakeDecisionHandler::bytes)
                .defaultIfEmpty(new byte[0])
                .map(JSON::readTree)
                .flatMap(body -> this.keys.accepts(tenantId, warehouseId, EngineQuestion.keyOf(body))
                        .flatMap(accepted -> {
                            if (!accepted) {
                                log.warn("Lake decisions: key refused for warehouse {}", warehouseId);
                                return status(HttpStatus.FORBIDDEN);
                            }
                            EngineQuestion question = EngineQuestion.parse(body);
                            return this.tenants.findTenantById(tenantId)
                                    .flatMap(tenant -> answer(tenant, warehouseId, kind, question))
                                    .switchIfEmpty(Mono.defer(() -> status(HttpStatus.FORBIDDEN)));
                        }))
                .onErrorResume(DataBufferLimitException.class, e -> status(HttpStatus.CONTENT_TOO_LARGE))
                .onErrorResume(tools.jackson.core.JacksonException.class, e -> status(HttpStatus.BAD_REQUEST))
                .onErrorResume(EngineQuestion.Malformed.class, e -> status(HttpStatus.BAD_REQUEST))
                .onErrorResume(e -> {
                    log.warn("Lake decisions: no answer for warehouse {} ({}): {}", warehouseId, kind, e.toString());
                    return status(HttpStatus.SERVICE_UNAVAILABLE);
                });
    }

    private Mono<ServerResponse> answer(Tenant tenant, String warehouseId, String kind, EngineQuestion question) {
        return switch (kind) {
            case "allow" -> this.decisions.allow(tenant, warehouseId, question)
                    .timeout(PATIENCE)
                    .flatMap(allowed -> ok(JSON.createObjectNode().put("result", allowed)));
            // An empty list hides everything: the safe answer to a doubt.
            case "batch" -> this.decisions.batch(tenant, question)
                    .timeout(PATIENCE)
                    .onErrorResume(e -> {
                        log.warn("Lake decisions: list not filtered for warehouse {}, nothing shown: {}", warehouseId, e.toString());
                        return Mono.just(java.util.List.of());
                    })
                    .flatMap(indexes -> ok(list(indexes, (out, i) -> out.add(i.intValue()))));
            case "rows" -> this.decisions.rowFilters(tenant, question)
                    .timeout(PATIENCE)
                    .flatMap(filters -> ok(list(filters, (out, f) -> out.addObject().put("expression", f))));
            case "masks" -> this.decisions.columnMasks(tenant, question)
                    .timeout(PATIENCE)
                    .flatMap(masks -> ok(list(masks, (out, m) -> out.addObject().put("index", m.index())
                            .putObject("viewExpression").put("expression", m.expression()))));
            default -> status(HttpStatus.NOT_FOUND);
        };
    }

    private static <T> ObjectNode list(java.util.List<T> items, BiConsumer<ArrayNode, T> write) {
        ObjectNode body = JSON.createObjectNode();
        ArrayNode result = body.putArray("result");
        items.forEach(item -> write.accept(result, item));
        return body;
    }

    private static Mono<ServerResponse> ok(ObjectNode body) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static Mono<ServerResponse> status(HttpStatus status) {
        ServerResponse.BodyBuilder response = ServerResponse.status(status);
        return (status == HttpStatus.SERVICE_UNAVAILABLE ? response.header(HttpHeaders.RETRY_AFTER, "1") : response).build();
    }

    private static byte[] bytes(DataBuffer buffer) {
        byte[] bytes = new byte[buffer.readableByteCount()];
        buffer.read(bytes);
        DataBufferUtils.release(buffer);
        return bytes;
    }
}
