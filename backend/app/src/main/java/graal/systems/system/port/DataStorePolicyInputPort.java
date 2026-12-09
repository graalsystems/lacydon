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
import graal.systems.system.DataStoreEnginePolicy;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** La politique des moteurs de magasins gérés (ADR 0120 §3, décision D4). */
public interface DataStorePolicyInputPort {

    /** La politique EFFECTIVE de chaque moteur pour le locataire de l'appel, ses motifs d'indisponibilité ; pour tous. */
    Flux<DataStoreEnginePolicy> findEngines(Tenant tenant);

    /** La politique effective d'un moteur pour un locataire : sa ligne, sinon le défaut, sinon celui du code. */
    Mono<DataStoreEnginePolicy> effective(Tenant tenant, String engine);

    /** La politique PAR DÉFAUT d'un moteur ; administrateur de la plateforme seul. Le corps est lu après le droit. */
    Mono<DataStoreEnginePolicy> setDefault(String engine, Mono<DataStoreEnginePolicy> body);

    /** La politique d'un moteur pour UN locataire (licence BYOL comprise) ; administrateur de la plateforme seul. */
    Mono<DataStoreEnginePolicy> setForTenant(String tenantId, String engine, Mono<DataStoreEnginePolicy> body);

    /** Le locataire revient au défaut ; administrateur de la plateforme seul ; 404 s'il n'avait pas de ligne. */
    Mono<Void> deleteForTenant(String tenantId, String engine);
}
