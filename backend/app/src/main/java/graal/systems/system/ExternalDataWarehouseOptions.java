package graal.systems.system;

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

import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public abstract class ExternalDataWarehouseOptions extends DataWarehouseOptions {
    private String host;
    private Integer port;
    private String database;
    private String schema;
    /**
     * Chiffrement de la connexion : {@code disable}, {@code require} (chiffré, certificat non vérifié)
     * ou {@code verify} (chiffré et vérifié par le magasin de la JVM). Absent : le défaut du pilote
     * ({@code prefer} pour PostgreSQL, TLS vérifié pour SQL Server). Lot L07, 2026-10-10.
     */
    private String sslMode;
    /**
     * Moteur GÉRÉ seulement (ADR 0100) : le type d'instance du pod que graal déploie. Sans effet sur un
     * entrepôt externe.
     */
    private String instanceType;
    /** Moteur GÉRÉ seulement : la taille du volume (quantité Kubernetes, {@code 10Gi} par défaut). */
    private String storageSize;
    /** Moteur GÉRÉ seulement : la classe de stockage du volume ; absente, celle du cluster. */
    private String storageClass;
    /**
     * Moteur GÉRÉ seulement (ADR 0100, suite du lot 1, 2026-10-30), posé par le SERVEUR : le certificat auto-signé
     * (PEM, public) que graal a généré pour la base. graal-api l'épingle (chaîne et nom, verify-full) ; un client du
     * locataire peut l'épingler aussi. Jamais lu d'un corps de requête : effacé à la création, un PATCH qui le
     * change est refusé.
     */
    private String tlsCertificate;
    // Pas de champ `type` (2026-10-03) : c'est le discriminant polymorphe de DataWarehouseOptions
    // (@JsonTypeInfo property = "type"). Le champ homonyme, jamais lu (le pilote se choisit par
    // instanceof, ExternalJdbc), s'écrivait APRÈS le discriminant, à null : un aller-retour JSON
    // perdait le type, et tout PATCH d'un entrepôt externe sortait en 500 (InvalidTypeIdException).
}
