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
import reactor.core.publisher.Mono;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Port sortant (ADR 0104, lot 2, D2) : le catalogue {@code iceberg} d'un Trino DÉDIÉ, que le moteur lit et écrit à
 * travers le relais de graal-api vers Polaris, sous un principal PROPRE à l'entrepôt. Implémenté par
 * {@code graal.systems.system.iceberg.DedicatedIcebergCatalogs}.
 */
public interface DedicatedEngineCatalogAdapter {

    /** La clé du Secret du moteur qui porte {@code client_id:client_secret} (base64). */
    String CREDENTIAL_KEY = "iceberg-credential";
    /** Le compte d'ÉCRITURE du moteur (sortie {@code table} des jobs SQL), limité à {@code t_<locataire>}. */
    String WRITER_USER = "graal_writer";
    /** Le compte de LECTURE interne de graal-api (SELECT seul sur {@code t_<locataire>}), jamais remis à un utilisateur. */
    String READER_USER = "graal_reader";

    /**
     * Ce que le moteur reçoit : le modèle du gabarit, {@code client_id:client_secret}, le mot de passe du compte d'écriture
     * et les destinations {@code hôte:port} (le RGW ; le relais est ouvert par pod).
     */
    record Resolved(Map<String, Object> model, String credential, String writerPassword, String readerPassword,
                    Set<String> destinations) {
        @Override
        public String toString() {
            return "Resolved[model=" + this.model + ", destinations=" + this.destinations + "]";
        }
    }

    /** Le catalogue résolu, ou vide quand la plateforme ne sert pas le lac par Polaris. */
    Mono<Optional<Resolved>> resolve(Tenant tenant, String dwhId);

    /**
     * Comme {@link #resolve}, après avoir FAIT MONTER la génération du secret du moteur (revue ADR 0113, point 4) :
     * l'ancien secret est refusé dès le retour. Appelé à la reprise d'un moteur arrêté. Par défaut, sans rotation.
     */
    default Mono<Optional<Resolved>> rotate(Tenant tenant, String dwhId) {
        return resolve(tenant, dwhId);
    }

    /** La génération courante du secret du moteur (relue en base) ; 0 par défaut. */
    default Mono<Integer> generation(Tenant tenant, String dwhId) {
        return Mono.just(0);
    }

    /**
     * Comme {@link #rotate(Tenant, String)}, mais SEULEMENT si la génération vaut encore {@code expected} (rotation d'un
     * moteur EN MARCHE, revue du 2026-11-11) ; sinon 409 {@code DATAWAREHOUSE_ROTATION_IN_PROGRESS} : deux rotations
     * simultanées ne montent pas la génération deux fois.
     */
    default Mono<Optional<Resolved>> rotate(Tenant tenant, String dwhId, int expected) {
        return rotate(tenant, dwhId);
    }

    /** Remet la génération {@code from} à {@code to} (Secret non réécrit après la montée) ; sans effet par défaut. */
    default Mono<Void> restoreGeneration(Tenant tenant, String dwhId, int from, int to) {
        return Mono.empty();
    }

    /** Crée (ou répare) le principal propre à l'entrepôt ; sans catalogue REST, sans effet. */
    Mono<Void> ensurePrincipal(Tenant tenant, String dwhId);

    /** Supprime le principal avec l'entrepôt ; un échec est journalisé, il n'empêche pas la suppression. */
    Mono<Void> dropPrincipal(Tenant tenant, String dwhId);
}
