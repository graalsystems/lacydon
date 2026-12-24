package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.MetricManagerInputPort;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.Views;
import graal.systems.core.date.InstantFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.codec.JacksonCodecSupport;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class EnvHandler {

    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final MetricManagerInputPort metricManagerInputPort;
    private final InstantFactory instantFactory;

    public Mono<ServerResponse> getEnv(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(t -> ServerResponse.ok()
                        .contentType(Constants.DATA_ENV)
                        .hint(JacksonCodecSupport.JSON_VIEW_HINT, Views.Public.class)
                        .bodyValue(t))
                ;
    }

    public Mono<ServerResponse> getEndpoints(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(t -> ServerResponse.ok()
                        .contentType(MediaType.APPLICATION_JSON)
                        // Fixed order: Map.of changes order from one JVM to another (2026-11-04).
                        .bodyValue(endpoints(t.getMetadata().any())))
                ;
    }

    static java.util.Map<String, String> endpoints(java.util.Map<String, Object> metadata) {
        java.util.Map<String, String> body = new java.util.LinkedHashMap<>();
        for (String key : java.util.List.of("api-endpoint", "api-endpoint-internal", "streaming-endpoint", "streaming-endpoint-internal")) {
            Object value = metadata.get(key);
            body.put(key, value == null ? "" : value.toString());
        }
        return body;
    }

    public Mono<ServerResponse> findMetrics(ServerRequest request) {
        Instant from = request.queryParam("from").map(m -> Instant.parse(m)).orElse(this.instantFactory.now().minus(1, ChronoUnit.HOURS));
        Instant to = request.queryParam("to").map(m -> Instant.parse(m)).orElse(this.instantFactory.now());
        String metric = request.queryParam("metric").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("metric"));

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.metricManagerInputPort.getMetricsForTenant(tenant, metric, from, to)
                        .collectList()
                        .flatMap(e -> ServerResponse.ok()
                                .contentType(MediaType.APPLICATION_JSON)
                                .bodyValue(e))
                );
    }
}
