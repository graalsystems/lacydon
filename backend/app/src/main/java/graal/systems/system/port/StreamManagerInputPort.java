package graal.systems.system.port;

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

import graal.systems.system.Stream;
import graal.systems.system.StreamInspectRequest;
import graal.systems.system.StreamInspection;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Mono;

public interface StreamManagerInputPort {

    Mono<Page<Stream>> findStreams(Tenant tenant, Pageable pageRequest);

    Mono<Stream> findStreamById(Tenant tenant, String id);

    Mono<Stream> createStream(Tenant tenant, Stream stream);

    Mono<Stream> deleteStreamById(Tenant tenant, String id);

    Mono<Stream> updateStream(Tenant tenant, Stream oldStream, Stream newStream);

    /**
     * Without a topic: the list of the stream's topics. With one: its partitions and latest messages. Read-only,
     * under {@code /stream/read}, body read after the permission; empty if the stream does not exist.
     */
    Mono<StreamInspection> inspectStream(Tenant tenant, String id, Mono<StreamInspectRequest> body);

}
