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

import graal.systems.security.rbac.ReadableRows;
import graal.systems.system.Device;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface DeviceRepositoryAdapter {

    Flux<Device> findAllDevices(Tenant tenant);

    /** A page of what may be read, filtered in the database on {@code online} too (lot E4); {@code null}: every state. */
    Mono<Page<Device>> findAllDevices(Tenant tenant, Pageable pageable, Boolean online, ReadableRows readable);

    Mono<Device> findDeviceById(Tenant tenant, String id);

    Mono<Device> updateDevice(Tenant tenant, Device device);

    Mono<Device> createDevice(Tenant tenant, Device device);

    Mono<Void> deleteDevice(Tenant tenant, Device device);

}
