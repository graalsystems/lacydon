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

    /** Le rapport du moteur ({@code [schéma par tâche, frameworks]}), tel qu'il le rend. */
    @Override
    public Mono<String> check(String program, String source, String destination) {
        return validateProgram(program, destination)
                .map(r -> r.getBody() == null ? "null" : this.objectMapper.writeValueAsString(r.getBody()));
    }

    /**
     * Genere le code d'un DAG.
     *
     * <h2>Ce qui change ({@code docs/handoff/J2.md} §2ter, point 2)</h2>
     * <p>Cette methode appelait {@code POST /code?language=…}. Cette route est marquee
     * {@code # ----- DEPRECATED -----} cote Python depuis le <strong>2023-10-31</strong>
     * (commit {@code da0361a66}), remplacee le meme jour par {@code POST /tasks/actions}. Le Java
     * avait rattrape pour la VALIDATION une semaine plus tard, et jamais pour la generation :
     * deux ans et trois mois. Elle a survecu parce qu'aucun test Python ne couvrait
     * {@code /tasks/actions} pendant que le helper e2e tapait la route depreciee — le seul filet
     * gardait en vie exactement ce qu'il fallait retirer.</p>
     *
     * <p>Meme route, meme corps que {@link #isValid}, seul le {@code type} change
     * ({@code code} au lieu de {@code verify}) : c'est ce qui permet a {@code lowcode/} de
     * supprimer {@code POST /code} maintenant qu'il n'a plus d'appelant.</p>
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
     * Le moteur low-code injoignable (arrêté, nom introuvable, connexion refusée) : 503
     * {@code SERVICE_UNAVAILABLE}, comme MLflow et le noyau — pas un 500 {@code UNKNOWN} anonyme (mesuré le
     * 2026-10-29 : {@code POST /code?download} avec un moteur absent). Une réponse du moteur, même en erreur,
     * garde son traitement.
     */
    static ServiceUnavailableException unavailable(WebClientRequestException e) {
        log.warn("Moteur low-code injoignable : {}", e.getMessage());
        return new ServiceUnavailableException("lowcode");
    }

    /**
     * Le corps attendu par {@code POST /tasks/actions} :
     * {@code {"type": "verify"|"code", "language": <LanguageType>, "dag": {…}}}.
     *
     * <p>{@code language} est le {@code LanguageType} du service low-code, pas le {@code mode} du
     * job : {@code apache_beam} y devient {@code beam}, et {@code ray} est refuse ici, avec le nom
     * du champ fautif, plutot que de revenir en 422 pydantic. Voir {@link LowCodeLanguages}.</p>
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

        // Revue du 2026-09-30, point 6 : plus de journal du DAG en debug — il pouvait porter des
        // identifiants (password, sas_token, clés d'un job écrit avant le correctif).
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
