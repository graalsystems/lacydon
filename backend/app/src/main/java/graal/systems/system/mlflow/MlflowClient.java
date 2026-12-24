package graal.systems.system.mlflow;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.ServiceUnavailableException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.util.UriUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.StringJoiner;

/**
 * The client of the INTERNAL OSS MLflow server (decision D3), for the graal-api adapters that
 * use it as a store: model registry and experiments (ADR 0042). It relays no
 * token: MLflow has no authentication of its own, only graal-api reaches it (the
 * {@code /mlflow/**} proxy for the {@code mlflow} client, this client for the {@code /api/v1} API).
 *
 * <ul>
 *   <li>no server configured ({@code graal.mlflow.url} empty): {@link FeatureDisabledException}
 *       "mlflow" (501, rule 2);</li>
 *   <li>server unreachable, or 5xx / unreadable response: {@link ServiceUnavailableException} (503);</li>
 *   <li>404 or {@code RESOURCE_DOES_NOT_EXIST}: {@link MlflowError} with {@code notFound()} true —
 *       the adapter turns it into a {@code Mono.empty()};</li>
 *   <li>other 4xx: {@link MlflowError} carrying MLflow's code and message (invalid parameter,
 *       resource already exists).</li>
 * </ul>
 */
@Slf4j
public class MlflowClient {

    static final String TRACKING = "/api/2.0/mlflow/";
    static final String ARTIFACTS = "/api/2.0/mlflow-artifacts/artifacts";

    private final String baseUrl;
    private final WebClient client;
    private final JsonMapper json = JsonMapper.builder().build();

    /** An error returned by MLflow (4xx). */
    public static final class MlflowError extends RuntimeException {
        private final int status;
        private final String code;

        MlflowError(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        public int status() {
            return this.status;
        }

        public String code() {
            return this.code;
        }

        public boolean notFound() {
            return this.status == 404 || "RESOURCE_DOES_NOT_EXIST".equals(this.code);
        }

        public boolean alreadyExists() {
            return "RESOURCE_ALREADY_EXISTS".equals(this.code);
        }
    }

    public MlflowClient(String baseUrl, WebClient client) {
        String value = baseUrl == null ? "" : baseUrl.trim();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        this.baseUrl = value;
        this.client = client;
    }

    public boolean configured() {
        return !this.baseUrl.isEmpty();
    }

    public JsonMapper json() {
        return this.json;
    }

    public ObjectNode object() {
        return this.json.createObjectNode();
    }

    public Mono<JsonNode> get(String operation, Map<String, String> query) {
        return call(HttpMethod.GET, TRACKING + operation, query, null);
    }

    public Mono<JsonNode> post(String operation, ObjectNode body) {
        return call(HttpMethod.POST, TRACKING + operation, Map.of(), body);
    }

    public Mono<JsonNode> patch(String operation, ObjectNode body) {
        return call(HttpMethod.PATCH, TRACKING + operation, Map.of(), body);
    }

    public Mono<JsonNode> delete(String operation, ObjectNode body) {
        return call(HttpMethod.DELETE, TRACKING + operation, Map.of(), body);
    }

    /** The listing of a served artifact folder: {@code {"files":[{"path","is_dir","file_size"}]}}. */
    public Mono<JsonNode> listArtifacts(String path) {
        return call(HttpMethod.GET, ARTIFACTS, Map.of("path", path), null);
    }

    /** The content of a served artifact, as a stream. */
    public Flux<DataBuffer> downloadArtifact(String path) {
        if (!configured()) {
            return Flux.error(new FeatureDisabledException("mlflow"));
        }
        StringJoiner segments = new StringJoiner("/");
        for (String segment : path.split("/")) {
            segments.add(UriUtils.encodePathSegment(segment, StandardCharsets.UTF_8));
        }
        return this.client.get()
                .uri(URI.create(this.baseUrl + ARTIFACTS + "/" + segments))
                .retrieve()
                .onStatus(status -> status.isError(), response -> response.bodyToMono(byte[].class)
                        .defaultIfEmpty(new byte[0])
                        .map(bytes -> error(response.statusCode().value(), bytes)))
                .bodyToFlux(DataBuffer.class)
                .onErrorMap(e -> !(e instanceof MlflowError) && !(e instanceof ServiceUnavailableException), this::unreachable);
    }

    private Mono<JsonNode> call(HttpMethod method, String path, Map<String, String> query, ObjectNode body) {
        if (!configured()) {
            return Mono.error(new FeatureDisabledException("mlflow"));
        }
        StringBuilder uri = new StringBuilder(this.baseUrl).append(path);
        if (!query.isEmpty()) {
            StringJoiner parameters = new StringJoiner("&");
            query.forEach((key, value) -> parameters.add(UriUtils.encodeQueryParam(key, StandardCharsets.UTF_8)
                    + "=" + UriUtils.encodeQueryParam(value, StandardCharsets.UTF_8)));
            uri.append('?').append(parameters);
        }
        WebClient.RequestBodySpec spec = this.client.method(method)
                .uri(URI.create(uri.toString()))
                .accept(MediaType.APPLICATION_JSON);
        WebClient.RequestHeadersSpec<?> request = body == null ? spec
                : spec.contentType(MediaType.APPLICATION_JSON).bodyValue(this.json.writeValueAsBytes(body));
        return request.exchangeToMono(response -> response.bodyToMono(byte[].class)
                        .defaultIfEmpty(new byte[0])
                        .flatMap(bytes -> {
                            int status = response.statusCode().value();
                            if (response.statusCode().is2xxSuccessful()) {
                                return Mono.just(bytes.length == 0 ? this.json.createObjectNode() : tree(bytes));
                            }
                            if (response.statusCode().is4xxClientError()) {
                                return Mono.error(error(status, bytes));
                            }
                            log.warn("MLflow server: {} {} answered {}", method, path, status);
                            return Mono.error(new ServiceUnavailableException("mlflow"));
                        }))
                .onErrorMap(e -> !(e instanceof MlflowError) && !(e instanceof ServiceUnavailableException), this::unreachable);
    }

    private MlflowError error(int status, byte[] bytes) {
        String code = null;
        String message = "MLflow answered " + status;
        try {
            JsonNode node = this.json.readTree(bytes);
            if (node != null && node.isObject()) {
                code = node.path("error_code").asString(null);
                message = node.path("message").asString(message);
            }
        } catch (JacksonException e) {
            // non-JSON body: the status is enough
        }
        return new MlflowError(status, code, message);
    }

    private JsonNode tree(byte[] bytes) {
        try {
            return this.json.readTree(bytes);
        } catch (JacksonException e) {
            throw new ServiceUnavailableException("mlflow");
        }
    }

    private Throwable unreachable(Throwable e) {
        log.warn("MLflow server unreachable ({}): {}", this.baseUrl, e.toString());
        return new ServiceUnavailableException("mlflow");
    }
}
