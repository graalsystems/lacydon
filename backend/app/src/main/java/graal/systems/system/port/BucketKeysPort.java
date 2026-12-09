package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

import java.util.Optional;

/**
 * Les clés S3 d'un bucket pour une identité, aux règles des runs ({@code LowCodeS3Credentials}) : le bucket porte
 * le label {@code graal.systems/project} = le projet nommé, et l'identité a {@code /bucket/read} ET
 * {@code /bucket/edit} sur lui, par ses seules affectations. Sert au pont YARN (ADR 0054) : le client Hadoop écrit
 * son staging et lit ses données dans le bucket du pont. Vide sur tout refus, sans dire lequel des critères manque.
 */
public interface BucketKeysPort {

    /**
     * Les clés en clair : jamais journalisées ({@link #toString()} les masque). {@code sessionToken} : présent pour des
     * clés TEMPORAIRES (STS) ; {@code endpoint} et {@code region} : ceux du bucket (pas des secrets), pour joindre son STS.
     */
    record Keys(String accessKey, String secretKey, String sessionToken, String endpoint, String region) {

        public Keys(String accessKey, String secretKey) {
            this(accessKey, secretKey, null, null, null);
        }

        @Override
        public String toString() {
            return "Keys[***]";
        }
    }

    Mono<Optional<Keys>> keysFor(Tenant tenant, String identityId, String projectId, String bucketName);
}
