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
import graal.systems.system.DataStore;
import graal.systems.system.PagedLogs;
import graal.systems.system.DataStoreCredentials;
import reactor.core.publisher.Mono;

/**
 * Le déploiement d'un magasin GÉRÉ (ADR 0120 §2) dans le namespace de l'infrastructure fiable et privée du locataire :
 * StatefulSet multi-réplicas rendu par graal, Services, NetworkPolicy et Secrets ; ni opérateur ni CRD (ADR 0018).
 */
public interface DataStoreSchedulerAdapter {

    /**
     * Refuse AVANT tout secret et toute ligne : infrastructure absente, non fiable, partagée, sans namespace propre ou
     * namespace des runs ({@code INFRASTRUCTURE_WORKLOAD_UNSUPPORTED}), type d'instance inconnu, stockage invalide ou sans
     * classe, NetworkPolicy coupée (501). Pose ce que le serveur décide : hôte, adresses, version.
     */
    Mono<Void> prepare(Tenant tenant, DataStore dataStore);

    /**
     * StatefulSet à ZÉRO réplique, puis Services (ClusterIP et headless), NetworkPolicy et Secrets (possédés par le
     * StatefulSet), puis montée à {@code replication.replicas} : aucun pod sans sa politique réseau. Pose le certificat
     * (PEM, public) et les adresses. Un échec retire tout, volumes compris.
     */
    Mono<DataStore> create(Tenant tenant, DataStore dataStore, DataStoreCredentials credentials);

    /**
     * Les clés clientes et les clients externes d'un magasin existant (ADR 0126, Ecphoria) : re-rend le Secret des clés
     * (empreintes) et la NetworkPolicy depuis {@code dataStore} (qui porte les NOUVELLES options) et {@code credentials}
     * (les trois clés générées, relues du coffre), et ne redémarre les pods que si les clés ont changé. Idempotent : le
     * même appel une seconde fois ne change rien. Par défaut : 501.
     */
    default Mono<Void> updateAccess(Tenant tenant, DataStore dataStore, DataStoreCredentials credentials) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("datastore." + dataStore.getEngine() + ".update-access"));
    }

    /** Change le nombre de réplicas d'un magasin en marche (montée en place). */
    Mono<Void> scale(Tenant tenant, DataStore dataStore, int replicas);

    /** {@code replication.replicas} réplicas. */
    Mono<Void> start(Tenant tenant, DataStore dataStore);

    /** Zéro réplique : les volumes sont gardés. */
    Mono<Void> stop(Tenant tenant, DataStore dataStore);

    /** Retire les objets ; les volumes restent, sauf {@code purge}. */
    Mono<Void> delete(Tenant tenant, DataStore dataStore, boolean purge);

    /** {@code running}, {@code starting}, {@code degraded}, {@code stopped}, {@code failed} ou {@code unknown}. */
    Mono<String> findStatus(Tenant tenant, DataStore dataStore);

    /** Les dernières lignes des journaux de ses pods. */
    Mono<PagedLogs> getLogs(Tenant tenant, DataStore dataStore, String cursor);

    /**
     * Descente d'échelle (ADR 0120 §3, lot 9) : attend que le pod de l'ordinal {@code ordinal} (déjà retiré du
     * StatefulSet) soit parti, au plus {@code timeout}, puis supprime ses volumes ({@code data-<statefulset>-<ordinal>}) —
     * sans quoi un vieil état de cluster reviendrait à la prochaine montée. Par défaut : 501.
     */
    default Mono<Void> retire(Tenant tenant, DataStore dataStore, int ordinal, java.time.Duration timeout) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("datastore.scale-down"));
    }
}
