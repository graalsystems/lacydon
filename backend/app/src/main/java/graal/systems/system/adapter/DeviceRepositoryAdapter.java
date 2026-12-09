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

import graal.systems.system.Device;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface DeviceRepositoryAdapter {

    Flux<Device> findAllDevices(Tenant tenant);

    Mono<Page<Device>> findAllDevices(Tenant tenant, Pageable pageable);

    /**
     * Comme {@link #findAllDevices(Tenant, Pageable)}, filtré en base sur {@code online} (lot E4) : {@code true}
     * = en ligne d'après la dernière presence, {@code false} = hors ligne (un device {@code kubeconfig}, qui
     * n'émet pas de presence, n'est ni l'un ni l'autre) ; {@code null} = tous.
     */
    default Mono<Page<Device>> findAllDevices(Tenant tenant, Pageable pageable, Boolean online) {
        return findAllDevices(tenant, pageable);
    }

    Mono<Device> findDeviceById(Tenant tenant, String id);

    Mono<Device> updateDevice(Tenant tenant, Device device);

    Mono<Device> createDevice(Tenant tenant, Device device);

    Mono<Void> deleteDevice(Tenant tenant, Device device);

}
