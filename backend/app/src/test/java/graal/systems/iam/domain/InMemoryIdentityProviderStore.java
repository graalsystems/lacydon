// SPDX-License-Identifier: Apache-2.0
package graal.systems.iam.domain;

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.iam.IdentityProvider;
import graal.systems.iam.adapter.LocalIdentityProviderRepositoryAdapter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/** La table {@code s_iam.identity_provider}, en mémoire, par locataire ; chaque lecture rend une COPIE (comme la base). */
public final class InMemoryIdentityProviderStore implements LocalIdentityProviderRepositoryAdapter {
    public final Map<String, Map<String, IdentityProvider>> rows = new HashMap<>();
    public int creates;
    public int updates;
    public int deletes;

    public Map<String, IdentityProvider> of(Tenant tenant) {
        return this.rows.computeIfAbsent(tenant.getId(), t -> new LinkedHashMap<>());
    }

    @Override
    public Mono<IdentityProvider> createIdentityProvider(Tenant tenant, IdentityProvider provider) {
        this.creates++;
        of(tenant).put(provider.getId(), copy(provider));
        return Mono.just(provider);
    }

    @Override
    public Mono<Void> deleteIdentityProviderById(Tenant tenant, String id) {
        this.deletes++;
        of(tenant).remove(id);
        return Mono.empty();
    }

    @Override
    public Mono<Void> deleteIdentityProvider(Tenant tenant) {
        this.deletes++;
        return Mono.empty();
    }

    @Override
    public Mono<IdentityProvider> updateIdentityProvider(Tenant tenant, IdentityProvider provider) {
        this.updates++;
        of(tenant).put(provider.getId(), copy(provider));
        return Mono.just(provider);
    }

    @Override
    public Flux<IdentityProvider> findIdentityProviders(Tenant tenant) {
        return Flux.fromIterable(new ArrayList<>(of(tenant).values())).map(InMemoryIdentityProviderStore::copy);
    }

    @Override
    public Mono<IdentityProvider> findIdentityProviderById(Tenant tenant, String id) {
        return Mono.justOrEmpty(of(tenant).get(id)).map(InMemoryIdentityProviderStore::copy);
    }

    public static IdentityProvider copy(IdentityProvider source) {
        IdentityProvider copy = new IdentityProvider();
        copy.setId(source.getId());
        copy.setTenantId(source.getTenantId());
        copy.setType(source.getType());
        copy.setName(source.getName());
        copy.setClientId(source.getClientId());
        copy.setClientSecret(source.getClientSecret());
        copy.setDescription(source.getDescription());
        copy.setCreated(source.getCreated());
        copy.setUpdated(source.getUpdated());
        Metadata metadata = new Metadata();
        if (source.getMetadata() != null) {
            source.getMetadata().any().forEach(metadata::set);
        }
        copy.setMetadata(metadata);
        return copy;
    }
}
