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

import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

public interface SecretManagerInputPort {

    Flux<Secret> findSecrets(Tenant tenant);

    Mono<Secret> findSecretById(Tenant tenant, String id);

    /**
     * Le secret SANS ouvrir sa valeur ({@code data} reste sous sa forme stockée) : ce que lit l'API, qui ne rend
     * jamais la valeur. Ne dépend donc pas du coffre externe du locataire (ADR 0095). Mêmes droits que
     * {@link #findSecretById}.
     */
    default Mono<Secret> findSecretMetadataById(Tenant tenant, String id) {
        return findSecretById(tenant, id);
    }

    Mono<Secret> createSecret(Tenant tenant, Secret secret);

    Mono<Secret> deleteSecretById(Tenant tenant, String id);

    Mono<Secret> updateSecret(Tenant tenant, Secret oldSecret, Secret newSecret);

    Flux<Secret> findSecretsByIds(Tenant tenant, List<String> ids);

    /**
     * La valeur d'un secret TENU par la plateforme ({@link graal.systems.system.HeldSecrets} : la clé racine d'un KDC
     * géré), que {@link #findSecretById} et {@link #findSecretsByIds} refusent à tout appelant. Sans contrôle de
     * droit : réservé au gestionnaire qui l'a créé, qui contrôle le sien avant. Vide si le secret n'existe pas ou
     * n'est pas tenu.
     */
    Mono<Secret> internalOpenHeldSecret(Tenant tenant, String id);

    /** Retire un secret tenu par la plateforme, que {@link #deleteSecretById} refuse. Mêmes réserves. */
    Mono<Secret> internalDeleteHeldSecret(Tenant tenant, String id);
}
