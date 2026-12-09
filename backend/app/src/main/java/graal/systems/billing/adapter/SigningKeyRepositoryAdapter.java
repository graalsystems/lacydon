package graal.systems.billing.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Mono;

/**
 * La clé de signature des factures générée par graal quand l'opérateur n'en fournit pas (ADR 0038) :
 * certificat en clair, clé privée SCELLÉE. Une seule ligne.
 */
public interface SigningKeyRepositoryAdapter {

    record StoredSigningKey(String id, String certificatePem, String sealedPrivateKey) {
        @Override
        public String toString() {
            return "StoredSigningKey[" + this.id + "]";
        }
    }

    Mono<StoredSigningKey> find(String id);

    /** Écrit la clé si aucune n'existe sous cet identifiant ; deux répliques concurrentes n'en gardent qu'une. */
    Mono<Void> insertIfAbsent(StoredSigningKey key);
}
