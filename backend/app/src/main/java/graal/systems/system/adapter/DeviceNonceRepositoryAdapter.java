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
 * The registry of nonces of a device's signed requests (ADR 0027, audit R3.6): table
 * {@code s_system.device_nonce}, unique key {@code (device_id, nonce)}, shared by all
 * replicas. A replay to the OTHER replica is refused just like to the same one.
 */
public interface DeviceNonceRepositoryAdapter {

    /**
     * Consumes {@code nonce} for {@code deviceId}. {@code true} the first time, {@code false} if
     * this pair has already been presented (conditional insert: two replicas receiving the same
     * nonce at the same instant, only one wins). Purges along the way the nonces seen before {@code
     * purgeBefore}.
     */
    Mono<Boolean> claim(String deviceId, String nonce, Instant seenAt, Instant purgeBefore);
}
