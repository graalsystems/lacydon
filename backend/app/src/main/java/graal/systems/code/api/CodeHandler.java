package graal.systems.code.api;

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

import graal.systems.code.StandardErrorCodes;
import graal.systems.code.port.CodeManagerInputPort;
import graal.systems.core.Blob;
import graal.systems.core.InternalException;
import graal.systems.core.BlobMetadata;
import graal.systems.core.ByteBufferBlob;
import graal.systems.core.SharedErrorCodes;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.http.codec.multipart.FormFieldPart;
import org.springframework.http.codec.multipart.Part;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyExtractors;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Optional;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class CodeHandler {

    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final CodeManagerInputPort codeManagerInputPort;

    /**
     * Deux usages de la même opération du contrat ({@code POST /code?download}, corps multipart) :
     * <ul>
     *   <li>la console envoie un DAG (partie fichier) et reçoit son code ;</li>
     *   <li>l'init-container {@code low-code} d'un run envoie la RÉFÉRENCE de son run (champs
     *       {@code job_id} et {@code run_id}) et reçoit le code de la définition STOCKÉE dans le job
     *       (correctif du 2026-09-29, {@code fix/lowcode-definition}) : la définition n'est plus dans
     *       la spec du pod. Seule l'identité du job peut le faire ({@link CodeManagerInputPort#downloadCodeForRun}).</li>
     * </ul>
     */
    public Mono<ServerResponse> downloadCode(ServerRequest request) {
        String source = request.queryParam("source").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("source"));
        String destination = request.queryParam("destination").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("destination"));
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> request.body(BodyExtractors.toParts()).collectList()
                        .flatMap(parts -> {
                            Optional<String> runId = field(parts, RUN_ID);
                            if (runId.isPresent()) {
                                String jobId = field(parts, JOB_ID).orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException(JOB_ID));
                                return this.codeManagerInputPort.downloadCodeForRun(tenant, source, destination, jobId, runId.get())
                                        .flatMap(CodeHandler::archive)
                                        // Revue du 2026-09-30, point 4 : un 404 identique pour « inconnu »
                                        // et « pas ton identité » (CodeManager ne distingue pas les deux).
                                        .onErrorResume(InternalException.class, e -> StandardErrorCodes.RUN_NOT_FOUND.getCode().equals(e.getError().getCode())
                                                ? ServerResponse.status(HttpStatus.NOT_FOUND).contentType(Constants.DATA_ERROR).bodyValue(e.getError())
                                                : Mono.error(e));
                            }
                            return this.codeManagerInputPort.downloadCode(
                                    tenant,
                                    source,
                                    destination,
                                    Flux.fromIterable(parts)
                                            .ofType(FilePart.class)
                                            .map(part -> {
                                                ByteBufferBlob blob = new ByteBufferBlob();
                                                blob.setData(part.content());
                                                BlobMetadata metadata = new BlobMetadata();
                                                metadata.setFilename(part.headers().getContentDisposition().getFilename());
                                                metadata.setSize(part.headers().getContentLength());
                                                metadata.setContentType(part.headers().getContentType());
                                                blob.setMetadata(metadata);
                                                return blob;
                                            }))
                                    .flatMap(CodeHandler::archive);
                        }));
    }

    private static Mono<ServerResponse> archive(Blob m) {
        return ServerResponse
                .ok()
                .contentType(MediaType.asMediaType(m.getMetadata().getContentType()))
                .contentLength(m.getMetadata().getSize())
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + m.getMetadata().getFilename() + "\"")
                .body(m.toBytes(), byte[].class);
    }

    static final String JOB_ID = "job_id";
    static final String RUN_ID = "run_id";

    /** La valeur d'un champ texte du formulaire, s'il est présent et non vide. */
    static Optional<String> field(List<Part> parts, String name) {
        return parts.stream()
                .filter(p -> p instanceof FormFieldPart && name.equals(p.name()))
                .map(p -> ((FormFieldPart) p).value())
                .filter(v -> v != null && !v.isBlank())
                .map(String::trim)
                .findFirst();
    }

    public Mono<ServerResponse> verifyCode(ServerRequest request) {
        String source = request.queryParam("source").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("source"));
        String destination = request.queryParam("destination").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("destination"));
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.codeManagerInputPort.verifyCode(
                                tenant,
                                source,
                                destination,
                                request.body(BodyExtractors.toParts())
                                        .ofType(FilePart.class)
                                        .map(part -> {
                                            ByteBufferBlob blob = new ByteBufferBlob();
                                            blob.setData(part.content());
                                            BlobMetadata metadata = new BlobMetadata();
                                            metadata.setFilename(part.headers().getContentDisposition().getFilename());
                                            metadata.setSize(part.headers().getContentLength());
                                            metadata.setContentType(part.headers().getContentType());
                                            blob.setMetadata(metadata);
                                            return blob;
                                        }))
                        .flatMap(m -> ServerResponse
                                .ok().build()
                        ))
                .onErrorResume(InternalError.class, e -> ServerResponse
                        .ok().build());
    }
}
