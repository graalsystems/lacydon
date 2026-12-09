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

import graal.systems.system.PagedLogs;
import graal.systems.system.Stream;
import graal.systems.system.Table;
import graal.systems.core.FirewallRule;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

public interface StreamSchedulerAdapter {

    /**
     * Tout ce qui peut refuser un flux géré, AVANT la moindre écriture (base, coffre, cluster) : moteur
     * servi, image configurée (501 {@code runtime-image/<moteur>}), type d'instance connu, configuration
     * admise. Pose aussi {@code stream.version} (la version du moteur de l'image).
     */
    default Mono<Void> prepare(Tenant tenant, Stream stream) {
        return Mono.empty();
    }

    /** L'adresse d'amorçage d'un flux géré, telle qu'un run du locataire la joint ; {@code null} si aucune. */
    default String address(Tenant tenant, Stream stream) {
        return null;
    }

    /**
     * L'adresse d'amorçage dans le namespace de l'infrastructure du flux (2026-10-26) ; vide si aucune. Par
     * défaut celle de {@link #address}, dans {@code graal.run.namespace}.
     */
    default Mono<String> relayAddress(Tenant tenant, Stream stream) {
        return Mono.justOrEmpty(address(tenant, stream));
    }

    Mono<Stream> create(Tenant tenant, Stream stream, Secret adminPassword, List<FirewallRule> rules);

    Mono<Void> start(Tenant tenant, Stream stream);

    Mono<Void> stop(Tenant tenant, Stream stream);

    Mono<Void> delete(Tenant tenant, Stream stream);

    Mono<PagedLogs> getLogs(Tenant tenant, Stream stream, String cursor);

    Mono<String> findStatus(Tenant tenant, Stream stream);

    Mono<Void> update(Tenant tenant, Stream stream);

}
