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
     * Sans sujet : la liste des sujets du flux. Avec : ses partitions et ses derniers messages. Lecture seule, sous
     * {@code /stream/read}, corps lu apres le droit ; vide si le flux n'existe pas.
     */
    Mono<StreamInspection> inspectStream(Tenant tenant, String id, Mono<StreamInspectRequest> body);

}
