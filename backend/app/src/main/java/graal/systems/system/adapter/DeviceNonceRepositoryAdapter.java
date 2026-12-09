package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Mono;

import java.time.Instant;

/**
 * Le registre des nonces des requêtes signées d'un appareil (ADR 0027, audit R3.6) : table
 * {@code s_system.device_nonce}, clé unique {@code (device_id, nonce)}, partagée par toutes les
 * répliques. Un rejeu vers l'AUTRE réplique est refusé comme vers la même.
 */
public interface DeviceNonceRepositoryAdapter {

    /**
     * Consomme {@code nonce} pour {@code deviceId}. {@code true} la première fois, {@code false} si
     * ce couple a déjà été présenté (insertion conditionnelle : deux répliques qui reçoivent le même
     * nonce au même instant, une seule gagne). Purge au passage les nonces vus avant {@code purgeBefore}.
     */
    Mono<Boolean> claim(String deviceId, String nonce, Instant seenAt, Instant purgeBefore);
}
