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

import java.util.List;

/**
 * Port sortant (ADR 0104, lot 2, D3) : le compte d'ÉCRITURE d'un Trino dédié (sortie {@code table} des jobs SQL),
 * limité par les règles du moteur au schéma {@code t_<locataire>} du catalogue {@code iceberg}, et le compte de LECTURE
 * interne de graal-api. Leurs mots de passe sont dérivés de la clé de signature de graal-api ET de la génération du
 * secret du moteur (ADR 0113, suite 2), jamais stockés ; implémenté par
 * {@code graal.systems.system.iceberg.DedicatedIcebergCatalogs}.
 *
 * <p>Les mots de passe sont rendus par une lecture FRAÎCHE de la génération, à chaque connexion : après une rotation
 * (reprise d'un moteur arrêté, {@code POST …/rotate}), graal-api ne se connecte jamais avec une génération périmée.
 * Les candidats suivent la génération courante (la précédente, puis la génération 0) : graal-api ne les essaie que sur
 * un refus d'AUTHENTIFICATION, le temps qu'un moteur en cours de redémarrage, ou déployé avant la suite 2, porte le
 * Secret de la génération courante. Le moteur, lui, ne connaît que les condensés de SA génération.</p>
 */
public interface EngineWriterCredentialsAdapter {

    /** Le catalogue du lac dans le moteur. */
    String catalog();

    /** Le nom du compte d'écriture. */
    String writerUser();

    /**
     * Les mots de passe candidats du compte d'écriture de CET entrepôt, génération courante d'abord (jamais vide quand le
     * catalogue REST est servi) ; vide sans catalogue REST.
     */
    Mono<List<String>> writerPasswords(Tenant tenant, String dataWarehouseId);

    /** Le nom du compte de LECTURE interne (SELECT seul sur le schéma du locataire). */
    default String readerUser() {
        return "graal_reader";
    }

    /**
     * Les mots de passe candidats du compte de lecture de CET entrepôt, génération courante d'abord ; vide sans catalogue
     * REST. L'appelant ne s'en sert qu'APRÈS avoir vérifié le droit {@code /catalog/read} de l'utilisateur.
     */
    default Mono<List<String>> readerPasswords(Tenant tenant, String dataWarehouseId) {
        return Mono.just(List.of());
    }
}
