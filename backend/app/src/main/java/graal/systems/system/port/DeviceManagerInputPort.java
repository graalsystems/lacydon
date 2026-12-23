package graal.systems.system.port;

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
import graal.systems.core.Blob;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface DeviceManagerInputPort {

    Mono<Device> updateDevice(Tenant tenant, Device oldDevice, Device newDevice);

    Flux<Device> findAllDevices(Tenant tenant);

    Mono<Page<Device>> findDevices(Tenant tenant, Pageable pageable);

    /** {@code GET /devices?online=true|false} (lot E4): {@code online} null = all. */
    default Mono<Page<Device>> findDevices(Tenant tenant, Pageable pageable, Boolean online) {
        return online == null ? findDevices(tenant, pageable)
                : findDevices(tenant, pageable).map(page -> new org.springframework.data.domain.PageImpl<>(
                page.getContent().stream().filter(d -> online.equals(d.getOnline())).toList(), page.getPageable(), page.getTotalElements()));
    }

    Mono<Device> findDeviceById(Tenant tenant, String id);

    Mono<Device> createDevice(Flux<Blob> parts);

    Mono<Device> deleteDeviceById(Tenant tenant, String id);

    /**
     * EDGE enrollment by code and CSR (ADR 0085 §7), called by {@code POST /api/v1/edge/enroll} once
     * the CSR is verified (proof of possession, P-256). Same rules as {@link #createDevice} (ADR
     * 0027): quota, enrollment consumed BEFORE creation (single use), untrusted device, no
     * owner set without a token — and the device is born in {@code agent} mode.
     *
     * @param consumeCode consumes the code (single use); {@code false}: refusal, nothing is created
     */
    Mono<Device> enrollAgent(Tenant tenant, String enrollmentId, java.security.PublicKey publicKey,
                             String name, String agentVersion, Mono<Boolean> consumeCode);
}
