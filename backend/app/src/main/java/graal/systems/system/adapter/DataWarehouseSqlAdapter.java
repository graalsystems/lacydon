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

import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.system.DataWarehouse;
import graal.systems.system.DataWarehouseQueryResult;
import graal.systems.system.SqlStatement;
import graal.systems.system.Table;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Les moteurs SQL d'un entrepôt, vus du domaine (ADR 0020, ADR 0021 D-O12).
 *
 * <ul>
 *   <li><strong>{@code trino}</strong> : un SCHÉMA du Trino de la PLATEFORME ({@code iceberg.t_<locataire>}),
 *       jamais un Trino déployé par locataire. L'adaptateur garde l'isolation : une requête qui lit
 *       une table hors de ce schéma est refusée.</li>
 *   <li><strong>moteurs externes</strong> (PostgreSQL, Snowflake, Synapse…) : JDBC direct, connexion
 *       en lecture seule, avec les identifiants de l'entrepôt.</li>
 * </ul>
 * Starburst n'en fait pas partie : son déploiement legacy (sous licence, avec un proxy du metastore
 * tiré de docker.io) est coupé en 501, licence ou non (dette 53, 2026-10-03).
 */
public interface DataWarehouseSqlAdapter {

    /** Vrai si le Trino de la plateforme est configuré (URL posée). */
    boolean isTrinoConfigured();

    /** La version affichée d'un entrepôt {@code trino} : celle du Trino de la plateforme. */
    String trinoVersion();

    /**
     * Le nom de fonction coupée (501) si le moteur de cet entrepôt ne peut pas être joint par
     * cette installation — pilote JDBC absent, Trino non configuré ; {@code null} sinon.
     */
    String missingFeature(DataWarehouse dataWarehouse);

    /** Les tables de l'entrepôt ({@code password} : secret ouvert d'un moteur externe, sinon {@code null}). */
    Flux<Table> findTables(Tenant tenant, DataWarehouse dataWarehouse, Secret password);

    /**
     * Un moteur SQL DÉDIÉ (ADR 0100) dont le coordinateur est prêt pour Kubernetes mais n'a pas fini de démarrer
     * ({@code /v1/info} : {@code "starting":true}, 2026-10-30) ; faux pour tout autre entrepôt, et quand on ne sait pas.
     */
    default Mono<Boolean> engineStarting(DataWarehouse dataWarehouse) {
        return Mono.just(false);
    }

    /** Exécute une instruction de lecture déjà classée et rend UNE page de résultat. */
    Mono<DataWarehouseQueryResult> query(Tenant tenant, DataWarehouse dataWarehouse, Secret password,
                                         SqlStatement statement, int page, int size);

    /**
     * Job SQL (F3.3, lot L05) : une LECTURE déjà classée, tout son résultat borné à {@code maxRows}
     * lignes (et à un plafond de caractères), sous le délai du job. Mêmes gardes que {@link #query}.
     */
    Mono<DataWarehouseQueryResult> queryForJob(Tenant tenant, DataWarehouse dataWarehouse, Secret password,
                                               SqlStatement statement, int maxRows, int timeoutSeconds);

    /**
     * Job SQL (F3.3, lot L05) : écrit le résultat d'une LECTURE déjà classée dans la table {@code table}
     * du schéma de l'entrepôt ({@code CREATE TABLE … AS}) et rend le nombre de lignes écrites. Trino de
     * la plateforme seulement ; la lecture est d'abord vérifiée par la garde de plan (aucune table hors
     * du schéma), sous l'utilisateur de session en lecture seule.
     */
    Mono<Long> createTableAs(Tenant tenant, DataWarehouse dataWarehouse, SqlStatement statement,
                             String table, boolean replace, int timeoutSeconds);
}
