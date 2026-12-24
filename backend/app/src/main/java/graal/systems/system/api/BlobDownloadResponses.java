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
 * The responses of an object download (bucket, library) that knows how to serve a byte range (2026-10-30):
 * 200 whole, 206 partial, 416 outside the object. Without a {@code Range} header, the response is the
 * previous one, byte for byte, plus {@code Accept-Ranges: bytes} when the storage knows how to bound.
 */
public final class BlobDownloadResponses {

    private BlobDownloadResponses() {
    }

    /**
     * The requested range, or {@code null}: no {@code Range}, a range to ignore ({@link ByteRange#parse}),
     * or an {@code If-Range}. The latter conditions the range on a version of the object that is not compared
     * here: serving the whole object is always correct (RFC 9110 §13.1.5), and no graal client
     * sends it.
     */
    public static ByteRange requestedRange(ServerRequest request) {
        HttpHeaders headers = request.headers().asHttpHeaders();
        if (headers.containsHeader(HttpHeaders.IF_RANGE)) {
            return null;
        }
        return ByteRange.parse(headers.getFirst(HttpHeaders.RANGE)).orElse(null);
    }

    /** {@code filename}: the name of the {@code Content-Disposition}, taken from the metadata (key or uploaded name). */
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
