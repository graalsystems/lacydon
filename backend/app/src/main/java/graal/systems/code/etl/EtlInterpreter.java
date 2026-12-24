package graal.systems.code.etl;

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


import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import graal.systems.code.StandardErrorCodes;
import graal.systems.code.adapter.InterpreterAdapter;
import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.ByteBufferBlob;
import graal.systems.core.ServiceUnavailableException;
import graal.systems.core.Tenant;
import graal.systems.core.lowcode.LowCodeLanguages;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.core.publisher.Mono;

import java.time.Instant;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class EtlInterpreter implements InterpreterAdapter {

    @Setter
    @Value("${etl.url}")
    private String etlUrl;

    private final WebClient client;

    private final ObjectMapper objectMapper;

    @Override
    public boolean isSupported(Tenant tenant, String source, String destination) {
        return "etl".equalsIgnoreCase(source);
    }

    @Override
    public Mono<Boolean> isValid(String program, String source, String destination) {
        return validateProgram(program, destination).map(r -> true);
    }

    /** The engine report ({@code [schema per task, frameworks]}), as it returns it. */
    @Override
    public Mono<String> check(String program, String source, String destination) {
        return validateProgram(program, destination)
                .map(r -> r.getBody() == null ? "null" : this.objectMapper.writeValueAsString(r.getBody()));
    }

    /**
     * Generates the code of a DAG.
     *
     * <h2>What changes ({@code docs/handoff/J2.md} §2ter, point 2)</h2>
     * <p>This method called {@code POST /code?language=…}. That route has been marked
     * {@code # ----- DEPRECATED -----} on the Python side since <strong>2023-10-31</strong>
     * (commit {@code da0361a66}), replaced the same day by {@code POST /tasks/actions}. The Java
     * had caught up for VALIDATION a week later, and never for generation:
     * two years and three months. It survived because no Python test covered
     * {@code /tasks/actions} while the e2e helper hit the deprecated route — the only safety net
     * kept alive exactly what had to be removed.</p>
     *
     * <p>Same route, same body as {@link #isValid}, only the {@code type} changes
     * ({@code code} instead of {@code verify}): this is what lets {@code lowcode/}
     * delete {@code POST /code} now that it has no caller left.</p>
     */
    public Mono<Blob> translate(String program, String source, String destination) {
        ObjectNode action;
        try {
            action = action("code", program, destination);
        } catch (Exception e) {
            return Mono.error(e);
        }
        return this.client
                .post()
                .uri(this.etlUrl + "/tasks/actions")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.parseMediaType("application/zip"))
                .bodyValue(action)
                .retrieve()
                .toEntityFlux(DataBuffer.class)
                .<Blob>map(clientEntity -> {
                    HttpHeaders httpHeaders = clientEntity.getHeaders();

                    ByteBufferBlob blob = new ByteBufferBlob();
                    blob.setData(clientEntity.getBody());

                    BlobMetadata metadata = new BlobMetadata();
                    MediaType mediaType = clientEntity.getHeaders().getContentType();
                    metadata.setContentType(mediaType);
                    long size = clientEntity.getHeaders().getContentLength();
                    metadata.setSize(size);
                    ContentDisposition contentDisposition = clientEntity.getHeaders().getContentDisposition();
                    metadata.setFilename(contentDisposition.getFilename());
                    metadata.setLastModified(Instant.ofEpochMilli(httpHeaders.getLastModified()));
                    blob.setMetadata(metadata);

                    return blob;
                })
                .onErrorMap(WebClientRequestException.class, EtlInterpreter::unavailable);
    }

    /**
     * The low-code engine unreachable (stopped, name not found, connection refused): 503
     * {@code SERVICE_UNAVAILABLE}, like MLflow and the kernel — not an anonymous 500 {@code UNKNOWN} (measured on
     * 2026-10-29: {@code POST /code?download} with the engine absent). A response from the engine, even an error,
     * keeps its handling.
     */
    static ServiceUnavailableException unavailable(WebClientRequestException e) {
        log.warn("Low-code engine unreachable: {}", e.getMessage());
        return new ServiceUnavailableException("lowcode");
    }

    /**
     * The body expected by {@code POST /tasks/actions}:
     * {@code {"type": "verify"|"code", "language": <LanguageType>, "dag": {…}}}.
     *
     * <p>{@code language} is the {@code LanguageType} of the low-code service, not the {@code mode} of the
     * job: {@code apache_beam} becomes {@code beam} there, and {@code ray} is refused here, with the name
     * of the faulty field, rather than coming back as a pydantic 422. See {@link LowCodeLanguages}.</p>
     */
    private ObjectNode action(String type, String program, String destination) {
        ObjectNode node = this.objectMapper.createObjectNode();
        node.set("dag", this.objectMapper.readValue(program, JsonNode.class));
        node.put("type", type);
        node.put("language", LowCodeLanguages.requireLanguageFor(destination));
        return node;
    }

    private Mono<ResponseEntity<JsonNode>> validateProgram(String program, String destination) {
        ObjectNode node;
        try {
            node = action("verify", program, destination);
        } catch (Exception e) {
            return Mono.error(e);
        }

        // Review of 2026-09-30, point 6: no more debug logging of the DAG — it could carry
        // credentials (password, sas_token, keys of a job written before the fix).
        log.debug("Validate program ({} bytes) on {}", program.length(), this.etlUrl + "/tasks/actions");

        return this.client
                .post()
                .uri(this.etlUrl + "/tasks/actions")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .bodyValue(node)
                .retrieve()
                .onStatus(httpStatus -> httpStatus.is4xxClientError(), resp -> Mono.empty())
                .toEntity(JsonNode.class)
                .flatMap(r -> {

                            if (r.getStatusCode().isError()) {
                                try {
                                    log.warn("Got error {}, with body {}", r.getStatusCode().value(), this.objectMapper.writeValueAsString(r.getBody()));
                                } catch (JacksonException e) {
                                    log.warn("Can not write JSON value", e);
                                    return Mono.error(e);
                                }
                            }

                            if (r.getStatusCode().is4xxClientError()) {
                                try {
                                    String message = r.getBody().get("detail").isArray() ?
                                            r.getBody().withArray("detail").get(0).get("msg").asText() :
                                            r.getBody().get("detail").asText();
                                    return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(message));
                                } catch (Exception e) {
                                    log.warn("Can not extract message: {}", r.getBody(), e);
                                    return Mono.error(StandardErrorCodes.UNKNOWN.wrapAsException());
                                }
                            } else if (!r.getStatusCode().is2xxSuccessful()) {
                                return Mono.error(StandardErrorCodes.UNKNOWN.wrapAsException());
                            }

                            return Mono.just(r);
                        }
                )
                .onErrorMap(WebClientRequestException.class, EtlInterpreter::unavailable);
    }
}
