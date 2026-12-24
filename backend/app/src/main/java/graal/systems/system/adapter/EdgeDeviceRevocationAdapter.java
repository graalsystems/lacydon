package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Device;
import reactor.core.publisher.Mono;

/**
 * The revocation of a device in {@code agent} mode (ADR 0085, debt 61), called AFTER its deletion:
 * no command goes to it anymore, its desired state is emptied, its open runs fail
 * ({@code DEVICE_REVOKED}), its open connection to the broker is closed (RabbitMQ management API).
 */
public interface EdgeDeviceRevocationAdapter {

    Mono<Void> revoke(Tenant tenant, Device device);
}
