package graal.systems.system.adapter;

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
 * The TCP leg of the HTTPS KDC proxy (lot KG2c, MS-KKDCP): sends a Kerberos message with its 4-octet length (RFC 4120
 * §7.2.2) to a KDC and returns its reply, framed the same way. Opaque bytes: nothing Kerberos is decoded. The address is
 * the one graal computed ({@link ManagedKdcSchedulerAdapter#relayAddress}), never one a caller gave.
 */
public interface ManagedKdcRelayAdapter {

    /**
     * One exchange, bounded in time and size. Errors: {@code BadGatewayException} {@code KERBEROS_KDC_UNREACHABLE} (refused,
     * timeout, a reply too long or ill-framed), {@code ServiceUnavailableException} {@code KERBEROS_KDC_PROXY_BUSY} (too many
     * exchanges in flight on this replica).
     */
    Mono<byte[]> exchange(String host, int port, byte[] framedRequest);
}
