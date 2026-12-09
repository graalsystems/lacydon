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
 * Le client du serveur MLflow OSS INTERNE (décision D3), pour les adaptateurs de graal-api qui
 * l'emploient comme magasin : registre de modèles et expériences (ADR 0042). Il ne relaie aucun
 * jeton : MLflow n'a pas d'authentification propre, seul graal-api le joint (le proxy
 * {@code /mlflow/**} pour le client {@code mlflow}, ce client pour l'API {@code /api/v1}).
 *
 * <ul>
 *   <li>aucun serveur configuré ({@code graal.mlflow.url} vide) : {@link FeatureDisabledException}
 *       « mlflow » (501, règle 2) ;</li>
 *   <li>serveur injoignable, ou réponse 5xx / illisible : {@link ServiceUnavailableException} (503) ;</li>
 *   <li>404 ou {@code RESOURCE_DOES_NOT_EXIST} : {@link MlflowError} avec {@code notFound()} vrai —
 *       l'adaptateur en fait un {@code Mono.empty()} ;</li>
 *   <li>autre 4xx : {@link MlflowError} portant le code et le message de MLflow (paramètre invalide,
 *       ressource déjà existante).</li>
 * </ul>
 */
@Slf4j
public class MlflowClient {

    static final String TRACKING = "/api/2.0/mlflow/";
    static final String ARTIFACTS = "/api/2.0/mlflow-artifacts/artifacts";

    private final String baseUrl;
    private final WebClient client;
    private final JsonMapper json = JsonMapper.builder().build();

    /** Une erreur rendue par MLflow (4xx). */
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

    /** La liste d'un dossier d'artefacts servis : {@code {"files":[{"path","is_dir","file_size"}]}}. */
    public Mono<JsonNode> listArtifacts(String path) {
        return call(HttpMethod.GET, ARTIFACTS, Map.of("path", path), null);
    }

    /** Le contenu d'un artefact servi, en flux. */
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
                            log.warn("Serveur MLflow : {} {} a répondu {}", method, path, status);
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
            // corps non JSON : le statut suffit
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
        log.warn("Serveur MLflow injoignable ({}) : {}", this.baseUrl, e.toString());
        return new ServiceUnavailableException("mlflow");
    }
}
