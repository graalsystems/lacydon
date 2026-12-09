package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * Les secrets d'un magasin géré, tirés par graal-api (ADR 0120) : {@code write} (compte ou clé d'ÉCRITURE, secret
 * TENU du coffre, réservé aux identités {@code /datastore/edit}) et {@code read} (LECTURE SEULE, TENU lui aussi depuis
 * la revue du 2026-11-14 — {@link HeldSecrets#DATASTORE_READ_LABEL} —, réservé aux identités {@code /datastore/read} ;
 * la connexion gérée n'en porte aucune copie). Pour un moteur à compte unique (Neo4j Community), {@code read} vaut
 * {@code write} et n'est pas scellé à part. Les deux partent aussi dans le Secret du namespace du client, possédé par le
 * StatefulSet. Jamais journalisés.
 *
 * <p>{@code admin} (lots 6 à 8, 2026-11-14) : le compte d'ADMINISTRATION du moteur quand il n'est pas celui d'écriture
 * — {@code admin} d'OpenSearch, {@code neo4j} de Neo4j Enterprise, {@code root} de Milvus. Secret TENU
 * ({@link HeldSecrets#DATASTORE_ADMIN_LABEL}), qu'aucune identité ne reçoit : graal-api seul l'ouvre, pour les gestes du
 * superutilisateur (drainage d'une descente d'échelle, lot 9). {@code null} quand la clé d'écriture administre déjà
 * (Qdrant) ou quand le moteur n'a qu'un compte (Neo4j Community).</p>
 */
public record DataStoreCredentials(String write, String read, String admin) {

    public DataStoreCredentials(String write, String read) {
        this(write, read, null);
    }

    @Override
    public String toString() {
        return "DataStoreCredentials[***]";
    }
}
