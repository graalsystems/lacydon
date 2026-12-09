package graal.systems.ai.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.AiException;
import graal.systems.ai.DriftReport;
import graal.systems.ai.port.DriftInputPort;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static graal.systems.ai.api.AiResponses.iso;
import static graal.systems.ai.api.LlmOpenAiHandler.body;

/** Le suivi de dérive : {@code POST/GET /endpoints/{endpointId}/samples}, {@code GET /endpoints/{endpointId}/drift}. */
@Component
public class DriftHandler {

    private final DriftInputPort drift;
    private final AiTenantResolver tenants;

    public DriftHandler(DriftInputPort drift, AiTenantResolver tenants) {
        this.drift = drift;
        this.tenants = tenants;
    }

    public Mono<ServerResponse> addSamples(ServerRequest request) {
        return this.tenants.tenant(request).flatMap(t -> body(request).flatMap(b -> this.drift.addSamples(t, request.pathVariable("endpointId"), b)))
                .flatMap(n -> ServerResponse.accepted().contentType(org.springframework.http.MediaType.APPLICATION_JSON).bodyValue(Map.of("accepted", n)))
                .onErrorResume(AiException.class, AiResponses::graalError);
    }

    public Mono<ServerResponse> findSamples(ServerRequest request) {
        int limit;
        try {
            limit = request.queryParam("limit").map(Integer::parseInt).orElse(100);
        } catch (NumberFormatException e) {
            return AiResponses.graalError(AiException.badRequest("WRONG_TYPE_PARAMETER", "limit must be an integer"));
        }
        return this.tenants.tenant(request).flatMap(t -> this.drift.findSamples(t, request.pathVariable("endpointId"), limit).map(s -> {
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("id", s.id());
                    out.put("timestamp", iso(s.timestamp()));
                    out.put("features", s.features());
                    out.put("prediction", s.prediction());
                    return out;
                }).collectList())
                .flatMap(AiResponses::ok)
                .onErrorResume(AiException.class, AiResponses::graalError);
    }

    static Instant instant(ServerRequest request, String name) {
        Optional<String> raw = request.queryParam(name);
        try {
            return raw.map(Instant::parse).orElse(null);
        } catch (DateTimeParseException e) {
            throw AiException.badRequest("WRONG_TYPE_PARAMETER", name + " must be an ISO-8601 instant");
        }
    }

    static Map<String, Object> report(DriftReport r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("endpoint_id", r.endpointId());
        out.put("status", r.status());
        out.put("min_samples", r.minSamples());
        out.put("reference", Map.of("from", iso(r.reference().from()), "to", iso(r.reference().to()), "count", r.reference().count()));
        out.put("current", Map.of("from", iso(r.current().from()), "to", iso(r.current().to()), "count", r.current().count()));
        List<Map<String, Object>> features = new ArrayList<>();
        for (DriftReport.Feature f : r.features()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", f.name());
            m.put("kind", f.kind());
            m.put("psi", f.psi());
            m.put("ks", f.ks());
            m.put("p_value", f.pValue());
            m.put("status", f.status());
            m.put("reference_count", f.referenceCount());
            m.put("current_count", f.currentCount());
            features.add(m);
        }
        out.put("features", features);
        return out;
    }

    public Mono<ServerResponse> drift(ServerRequest request) {
        Instant rFrom;
        Instant rTo;
        Instant cFrom;
        Instant cTo;
        Integer bins;
        try {
            rFrom = instant(request, "reference_from");
            rTo = instant(request, "reference_to");
            cFrom = instant(request, "current_from");
            cTo = instant(request, "current_to");
            bins = request.queryParam("bins").map(Integer::parseInt).orElse(null);
        } catch (AiException e) {
            return AiResponses.graalError(e);
        } catch (NumberFormatException e) {
            return AiResponses.graalError(AiException.badRequest("WRONG_TYPE_PARAMETER", "bins must be an integer"));
        }
        return this.tenants.tenant(request).flatMap(t -> this.drift.drift(t, request.pathVariable("endpointId"), rFrom, rTo, cFrom, cTo, bins))
                .map(DriftHandler::report).flatMap(AiResponses::ok)
                .onErrorResume(AiException.class, AiResponses::graalError);
    }
}
