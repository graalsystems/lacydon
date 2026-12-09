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

    /** {@code GET /devices?online=true|false} (lot E4) : {@code online} nul = tous. */
    default Mono<Page<Device>> findDevices(Tenant tenant, Pageable pageable, Boolean online) {
        return online == null ? findDevices(tenant, pageable)
                : findDevices(tenant, pageable).map(page -> new org.springframework.data.domain.PageImpl<>(
                page.getContent().stream().filter(d -> online.equals(d.getOnline())).toList(), page.getPageable(), page.getTotalElements()));
    }

    Mono<Device> findDeviceById(Tenant tenant, String id);

    Mono<Device> createDevice(Flux<Blob> parts);

    Mono<Device> deleteDeviceById(Tenant tenant, String id);

    /**
     * Enrôlement EDGE par code et CSR (ADR 0085 §7), appelé par {@code POST /api/v1/edge/enroll} une
     * fois la CSR vérifiée (preuve de possession, P-256). Même règles que {@link #createDevice} (ADR
     * 0027) : quota, enrôlement consommé AVANT la création (usage unique), device non fiable, aucun
     * propriétaire posé sans jeton — et le device naît en mode {@code agent}.
     *
     * @param consumeCode consomme le code (usage unique) ; {@code false} : refus, rien n'est créé
     */
    Mono<Device> enrollAgent(Tenant tenant, String enrollmentId, java.security.PublicKey publicKey,
                             String name, String agentVersion, Mono<Boolean> consumeCode);
}
