package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Blob;
import graal.systems.core.BlobDownload;
import graal.systems.core.BlobMetadata;
import graal.systems.core.ByteRange;
import graal.systems.core.ContentRange;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.util.function.Function;

/**
 * Les réponses d'un téléchargement d'objet (bucket, bibliothèque) qui sait servir une plage d'octets
 * (2026-10-30) : 200 entier, 206 partiel, 416 hors de l'objet. Sans en-tête {@code Range}, la réponse est
 * celle d'avant, octet pour octet, plus {@code Accept-Ranges: bytes} quand le stockage sait borner.
 */
public final class BlobDownloadResponses {

    private BlobDownloadResponses() {
    }

    /**
     * La plage demandée, ou {@code null} : pas de {@code Range}, une plage à ignorer ({@link ByteRange#parse}),
     * ou un {@code If-Range}. Ce dernier conditionne la plage à une version de l'objet que l'on ne compare
     * pas ici : servir l'objet entier est toujours juste (RFC 9110 §13.1.5), et aucun client de graal ne
     * l'envoie.
     */
    public static ByteRange requestedRange(ServerRequest request) {
        HttpHeaders headers = request.headers().asHttpHeaders();
        if (headers.containsHeader(HttpHeaders.IF_RANGE)) {
            return null;
        }
        return ByteRange.parse(headers.getFirst(HttpHeaders.RANGE)).orElse(null);
    }

    /** {@code filename} : le nom du {@code Content-Disposition}, tiré des métadonnées (clé ou nom déposé). */
    public static Mono<ServerResponse> toResponse(BlobDownload download, Function<BlobMetadata, String> filename) {
        return switch (download) {
            case BlobDownload.Whole whole -> {
                Blob blob = whole.blob();
                ServerResponse.BodyBuilder builder = ServerResponse.ok()
                        .contentType(MediaType.asMediaType(blob.getMetadata().getContentType()))
                        .contentLength(blob.getMetadata().getSize())
                        .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename.apply(blob.getMetadata()) + "\"");
                if (whole.rangesAccepted()) {
                    builder = builder.header(HttpHeaders.ACCEPT_RANGES, "bytes");
                }
                yield builder.body(BodyInserters.fromPublisher(blob.toDataBuffer(), DataBuffer.class));
            }
            case BlobDownload.Partial partial -> {
                Blob blob = partial.blob();
                ContentRange range = partial.range();
                yield ServerResponse.status(HttpStatus.PARTIAL_CONTENT)
                        .contentType(MediaType.asMediaType(blob.getMetadata().getContentType()))
                        .contentLength(range.length())
                        .header(HttpHeaders.CONTENT_RANGE, range.toHeader())
                        .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                        .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename.apply(blob.getMetadata()) + "\"")
                        .body(BodyInserters.fromPublisher(blob.toDataBuffer(), DataBuffer.class));
            }
            case BlobDownload.Unsatisfiable unsatisfiable -> ServerResponse.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                    .header(HttpHeaders.CONTENT_RANGE, ContentRange.unsatisfied(unsatisfiable.size()))
                    .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                    .build();
        };
    }
}
