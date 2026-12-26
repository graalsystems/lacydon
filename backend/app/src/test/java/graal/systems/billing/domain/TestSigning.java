package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.adapter.SigningKeyRepositoryAdapter;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import reactor.core.publisher.Mono;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** An in-memory key repository and a vault that prefixes: the real key generation, without a database. */
final class TestSigning {

    static final AtomicInteger SEALS = new AtomicInteger();

    static final class MemoryRepository implements SigningKeyRepositoryAdapter {
        final ConcurrentHashMap<String, StoredSigningKey> keys = new ConcurrentHashMap<>();

        @Override
        public Mono<StoredSigningKey> find(String id) {
            return Mono.justOrEmpty(this.keys.get(id));
        }

        @Override
        public Mono<Void> insertIfAbsent(StoredSigningKey key) {
            this.keys.putIfAbsent(key.id(), key);
            return Mono.empty();
        }

        @Override
        public Mono<Void> replacePrivateKey(String id, String former, String next) {
            this.keys.computeIfPresent(id, (k, key) -> key.sealedPrivateKey().equals(former)
                    ? new StoredSigningKey(id, key.certificatePem(), next) : key);
            return Mono.empty();
        }
    }

    static final TenantSecretStore PREFIXING = new TenantSecretStore() {
        @Override
        public String seal(Tenant tenant, String key, String plaintext) {
            SEALS.incrementAndGet();
            return "enc:test:" + tenant.getId() + ":" + plaintext;
        }

        @Override
        public String open(Tenant tenant, String key, String stored) {
            String prefix = "enc:test:" + tenant.getId() + ":";
            if (!stored.startsWith(prefix)) {
                throw new IllegalStateException("sealed for another context");
            }
            return stored.substring(prefix.length());
        }

        @Override
        public boolean isSealed(String stored) {
            return stored.startsWith("enc:test:");
        }
    };

    static InvoiceSigningKeys keys(BillingProperties properties) {
        return new InvoiceSigningKeys(new MemoryRepository(), PREFIXING, properties);
    }

    private TestSigning() {
    }
}
