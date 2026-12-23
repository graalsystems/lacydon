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

import graal.systems.system.PagedLogs;
import graal.systems.system.Stream;
import graal.systems.system.Table;
import graal.systems.core.FirewallRule;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

public interface StreamSchedulerAdapter {

    /**
     * Everything that can refuse a managed stream, BEFORE any write (database, vault, cluster): engine
     * served, image configured (501 {@code runtime-image/<engine>}), known instance type, accepted
     * configuration. Also sets {@code stream.version} (the engine version of the image).
     */
    default Mono<Void> prepare(Tenant tenant, Stream stream) {
        return Mono.empty();
    }

    /** The bootstrap address of a managed stream, as a tenant run reaches it; {@code null} if none. */
    default String address(Tenant tenant, Stream stream) {
        return null;
    }

    /**
     * The bootstrap address in the namespace of the stream's infrastructure (2026-10-26); empty if none. By
     * default that of {@link #address}, in {@code graal.run.namespace}.
     */
    default Mono<String> relayAddress(Tenant tenant, Stream stream) {
        return Mono.justOrEmpty(address(tenant, stream));
    }

    Mono<Stream> create(Tenant tenant, Stream stream, Secret adminPassword, List<FirewallRule> rules);

    Mono<Void> start(Tenant tenant, Stream stream);

    Mono<Void> stop(Tenant tenant, Stream stream);

    Mono<Void> delete(Tenant tenant, Stream stream);

    Mono<PagedLogs> getLogs(Tenant tenant, Stream stream, String cursor);

    Mono<String> findStatus(Tenant tenant, Stream stream);

    Mono<Void> update(Tenant tenant, Stream stream);

}
