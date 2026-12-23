package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Bucket;
import graal.systems.system.DataConnection;
import graal.systems.system.DataWarehouse;
import graal.systems.system.ManagedResource;
import graal.systems.system.Stream;
import graal.systems.system.port.ManagedConnectionsInputPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.function.Consumer;
import java.util.function.Function;

/**
 * What the routes of a managed resource do with its platform connection (ADR 0108): after a creation or a
 * modification, ensure it ({@link ManagedConnectionsInputPort#ensure}, OUTSIDE the resource's transaction);
 * on reading the detail, name it ({@code connection_id}).
 *
 * <p>A failure does NOT cancel the resource, which is already deployed: it is logged (error class only,
 * never a value) and the response leaves without {@code connection_id}; the leader startup catch-up
 * ({@code ManagedConnectionsReconciliation}) then creates it.</p>
 */
@Slf4j
@Component
public class ManagedConnectionLinks {

    private final ObjectProvider<ManagedConnectionsInputPort> port;

    public ManagedConnectionLinks(ObjectProvider<ManagedConnectionsInputPort> port) {
        this.port = port;
    }

    public Mono<DataWarehouse> ensure(Tenant tenant, DataWarehouse dataWarehouse) {
        return ensure(dataWarehouse.getId(), dataWarehouse, p -> p.ensure(tenant, dataWarehouse), dataWarehouse::setConnectionId);
    }

    public Mono<Stream> ensure(Tenant tenant, Stream stream) {
        return ensure(stream.getId(), stream, p -> p.ensure(tenant, stream), stream::setConnectionId);
    }

    public Mono<Bucket> ensure(Tenant tenant, Bucket bucket) {
        return ensure(bucket.getId(), bucket, p -> p.ensure(tenant, bucket), bucket::setConnectionId);
    }

    /** ADR 0120: a managed data store. */
    public Mono<graal.systems.system.DataStore> ensure(Tenant tenant, graal.systems.system.DataStore dataStore) {
        return ensure(dataStore.getId(), dataStore, p -> p.ensure(tenant, dataStore), dataStore::setConnectionId);
    }

    public Mono<graal.systems.system.DataStore> named(Tenant tenant, graal.systems.system.DataStore dataStore) {
        return named(tenant, ManagedResource.DATASTORE, dataStore.getId(), dataStore, dataStore::setConnectionId);
    }

    public Mono<DataWarehouse> named(Tenant tenant, DataWarehouse dataWarehouse) {
        return named(tenant, ManagedResource.DATAWAREHOUSE, dataWarehouse.getId(), dataWarehouse, dataWarehouse::setConnectionId);
    }

    public Mono<Stream> named(Tenant tenant, Stream stream) {
        return named(tenant, ManagedResource.STREAM, stream.getId(), stream, stream::setConnectionId);
    }

    public Mono<Bucket> named(Tenant tenant, Bucket bucket) {
        return named(tenant, ManagedResource.BUCKET, bucket.getId(), bucket, bucket::setConnectionId);
    }

    private <T> Mono<T> ensure(String id, T resource, Function<ManagedConnectionsInputPort, Mono<DataConnection>> work, Consumer<String> set) {
        ManagedConnectionsInputPort p = this.port.getIfAvailable();
        if (p == null) {
            return Mono.just(resource);
        }
        return work.apply(p)
                .doOnNext(c -> set.accept(c.getId()))
                .then(Mono.just(resource))
                .onErrorResume(e -> {
                    log.warn("Resource {}: platform connection not ensured, backfilled at the next startup ({})", id, e.getClass().getSimpleName());
                    return Mono.just(resource);
                });
    }

    private <T> Mono<T> named(Tenant tenant, ManagedResource kind, String id, T resource, Consumer<String> set) {
        ManagedConnectionsInputPort p = this.port.getIfAvailable();
        if (p == null) {
            return Mono.just(resource);
        }
        return p.connectionIdOf(tenant, kind, id)
                .doOnNext(set)
                .then(Mono.just(resource))
                .onErrorResume(e -> {
                    log.warn("Resource {}: unreadable platform connection ({})", id, e.getClass().getSimpleName());
                    return Mono.just(resource);
                });
    }
}
