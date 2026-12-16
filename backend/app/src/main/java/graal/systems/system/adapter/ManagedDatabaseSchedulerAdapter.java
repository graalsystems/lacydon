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
import graal.systems.system.DataWarehouse;
import reactor.core.publisher.Mono;

/**
 * Le déploiement d'un entrepôt GÉRÉ {@code postgresql}, {@code mysql} ou {@code mariadb} dans le namespace de
 * l'infrastructure fiable du locataire (ADR 0100). Distinct de {@link DataWarehouseSchedulerAdapter}
 * (Starburst, legacy) : il ne sert qu'aux bases relationnelles, lues ensuite comme des entrepôts externes.
 */
public interface ManagedDatabaseSchedulerAdapter {

    /**
     * Le compte de MIGRATION d'une base gérée (ADR 0100, addendum du 2026-11-12) : écriture, jamais superutilisateur. Le
     * conteneur {@code accounts} du pod le crée ou le réaligne à chaque démarrage (droits et mot de passe), depuis le Secret
     * {@code <svc>-migrate} du namespace du client ; graal-api ne le remet qu'au Secret d'un run {@code database-migration}
     * dont l'IDENTITÉ a {@code /datawarehouse/edit} sur l'entrepôt.
     */
    String MIGRATION_USER = "graal_migrate";

    /**
     * Refuse AVANT tout secret et toute ligne : infrastructure absente, non fiable, non Kubernetes, sans
     * namespace propre, ou namespace de la plateforme / {@code graal-run} / {@code kube-*}
     * ({@code INFRASTRUCTURE_WORKLOAD_UNSUPPORTED}). Pose ensuite ce que le serveur décide : hôte, port, base
     * par défaut, utilisateur, version.
     */
    Mono<Void> prepare(Tenant tenant, DataWarehouse dataWarehouse);

    /**
     * Crée StatefulSet, Service, NetworkPolicy puis le Secret (possédé par le StatefulSet) : {@code password} est celui du
     * superutilisateur (déploiement et administration seulement), {@code readOnlyPassword} celui du compte en lecture
     * seule, non superutilisateur, que l'init crée et que graal-api utilise en JDBC ; {@code migrationPassword} celui du
     * compte de migration ({@link #MIGRATION_USER}), dans son propre Secret {@code <svc>-migrate}.
     */
    Mono<DataWarehouse> create(Tenant tenant, DataWarehouse dataWarehouse, String password, String readOnlyPassword, String migrationPassword);

    /** Une réplique. */
    Mono<Void> start(Tenant tenant, DataWarehouse dataWarehouse);

    /**
     * TLS pour une base créée avant lui (lot 1, sans certificat) : certificat auto-signé neuf, son Secret dans le
     * namespace, puis le gabarit du pod mis à jour (le StatefulSet relance son pod, le volume ne bouge pas). Rend le
     * certificat (PEM, public) à garder dans la ligne ; idempotent (un second appel remplace le certificat).
     */
    Mono<String> enableTls(Tenant tenant, DataWarehouse dataWarehouse);

    /**
     * Le compte de migration pour une base créée avant lui (avant le 2026-11-12) : son Secret {@code <svc>-migrate} (possédé
     * par le StatefulSet), créé avec {@code candidatePassword} s'il n'existe pas — repris tel quel s'il est déjà le nôtre
     * (deux reprises concurrentes s'accordent sur UN mot de passe) —, puis le gabarit du pod re-rendu avec le conteneur
     * {@code accounts} (le StatefulSet relance son pod une fois, le volume ne bouge pas). Rend le mot de passe qui est dans
     * le Secret, à sceller dans le coffre. Idempotent.
     */
    Mono<String> enableMigrationAccount(Tenant tenant, DataWarehouse dataWarehouse, String candidatePassword);

    /** Zéro réplique : le volume est gardé. */
    Mono<Void> stop(Tenant tenant, DataWarehouse dataWarehouse);

    /** Retire les objets ; le volume reste, sauf {@code purge}. */
    Mono<Void> delete(Tenant tenant, DataWarehouse dataWarehouse, boolean purge);

    /**
     * ADR 0119 : crée, dans le namespace de l'infrastructure, un cluster Zalando EN STANDBY qui rejoue l'archive WAL-G de
     * la source (jamais un accès à la source). {@code credentials} : le JSON du secret du locataire. Défaut : refus.
     */
    default Mono<DataWarehouse> adopt(Tenant tenant, DataWarehouse dataWarehouse, java.util.Map<String, String> credentials) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("datawarehouse.adopted-cluster"));
    }

    /** ADR 0119 (2026-12-10) : réécrit la NetworkPolicy d'un cluster adopté d'après {@code options.adopt.client_namespaces}. Défaut : refus. */
    /**
     * ADR 0119 : pose (ou retire) l'identité S3 de sauvegarde d'un cluster adopté ({@code options.adopt.backup_secret}),
     * après avoir vérifié que le Secret existe (un {@code secretKeyRef} absent laisserait le pod sans démarrer).
     */
    default Mono<Void> updateAdoptedBackup(Tenant tenant, DataWarehouse dataWarehouse) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("datawarehouse.adopted-cluster"));
    }

    default Mono<Void> updateAdoptedClients(Tenant tenant, DataWarehouse dataWarehouse) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("datawarehouse.adopted-cluster"));
    }

    /** ADR 0119 : retire le standby (le cluster devient écrivable, irréversible). Défaut : refus. */
    default Mono<Void> promote(Tenant tenant, DataWarehouse dataWarehouse) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("datawarehouse.adopted-cluster"));
    }

    /**
     * Montée de MAJEURE d'une base PostgreSQL gérée (ADR 0100, addendum) ou d'un cluster adopté promu (ADR 0119) vers la majeure
     * que la plateforme déploie. Idempotent : un pas par appel. Rend {@code stopping}, {@code copying}, {@code failed}, {@code switched}
     * (base gérée) ou {@code upgrading} (l'opérateur Zalando la fait). {@code resume} : un suivi, jamais un nouveau départ. Défaut : refus.
     */
    default Mono<String> upgrade(Tenant tenant, DataWarehouse dataWarehouse, boolean resume) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("datawarehouse.managed-upgrade"));
    }

    /** {@code running}, {@code starting}, {@code stopped}, {@code failed} ou {@code unknown}. */
    Mono<String> findStatus(Tenant tenant, DataWarehouse dataWarehouse);
}
