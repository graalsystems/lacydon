package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.ConnectionInspection;
import graal.systems.system.ConnectionTestResult;
import graal.systems.system.DataConnection;
import graal.systems.system.DataWarehouse;

/**
 * Joindre une connexion pour la tester ou l'inspecter (F1.8, lot L07). Une implémentation par famille
 * ({@link #supports}) : bases par JDBC ({@code system.sql}), SFTP, API REST et HDFS
 * ({@code system.connection}). Les méthodes BLOQUENT (réseau, pilotes) : le domaine les appelle par
 * {@code Blocking.call}, jamais sur une boucle d'événements.
 *
 * <p>{@code secret} est la valeur OUVERTE du secret lié (mot de passe, clé privée, jeton), ou
 * {@code null} ; une implémentation ne la journalise jamais et ne la renvoie dans aucun message.</p>
 */
public interface ConnectionProbeAdapter {

    boolean supports(String type);

    /**
     * La garde de destination SEULE (politique {@code graal.connections.allowed-cidrs}), sans rien envoyer : le test
     * d'une connexion {@code http} par un run ({@code ConnectionTestRunInputPort}) la passe AVANT tout lancement.
     * BLOQUE (résolution DNS). Lève {@code CONNECTION_INVALID} sur une destination refusée ; rien par défaut.
     */
    default void checkDestination(DataConnection connection) {
    }

    ConnectionTestResult test(DataConnection connection, String secret);

    ConnectionInspection inspect(DataConnection connection, String secret, String object, int limit);

    /**
     * Une connexion qui désigne un entrepôt GÉRÉ du locataire (ADR 0108), lu et autorisé par le domaine : la destination
     * est celle de l'entrepôt ({@code <service>.<namespace>.svc}, politique de l'entrepôt géré) et la confiance TLS est
     * SON certificat épinglé, jamais {@code allowed-cidrs}. Par défaut : refusé (une famille qui ne sait pas joindre
     * un entrepôt géré ne retombe pas sur la règle ordinaire).
     */
    default ConnectionTestResult test(DataConnection connection, String secret, DataWarehouse managedWarehouse) {
        if (managedWarehouse == null) {
            return test(connection, secret);
        }
        throw new graal.systems.core.FeatureDisabledException("connection.managed." + connection.getType());
    }

    /** Voir {@link #test(DataConnection, String, DataWarehouse)}. */
    default ConnectionInspection inspect(DataConnection connection, String secret, String object, int limit, DataWarehouse managedWarehouse) {
        if (managedWarehouse == null) {
            return inspect(connection, secret, object, limit);
        }
        throw new graal.systems.core.FeatureDisabledException("connection.managed." + connection.getType());
    }

    /** Schéma et aperçu d'un fichier déjà lu (bucket S3) : {@code name} donne le format par son extension. */
    default ConnectionInspection preview(String name, byte[] content, int limit) {
        throw new UnsupportedOperationException("preview");
    }
}
