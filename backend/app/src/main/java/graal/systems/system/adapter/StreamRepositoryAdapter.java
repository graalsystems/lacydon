package graal.systems.system.adapter;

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

import graal.systems.security.rbac.ReadableRows;
import graal.systems.system.Stream;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface StreamRepositoryAdapter {

    Mono<Page<Stream>> findStreams(Tenant tenant, Pageable pageable, ReadableRows readable);

    Mono<Stream> findStreamById(Tenant tenant, String id);

    Mono<Stream> updateStream(Tenant tenant, Stream stream);

    Mono<Stream> createStream(Tenant tenant, Stream stream);

    Mono<Void> deleteStream(Tenant tenant, Stream stream);

    Flux<Stream> findAllStreams(Tenant tenant);
}
