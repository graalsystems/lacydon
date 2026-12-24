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
 * The secrets of a managed store, drawn by graal-api (ADR 0120): {@code write} (WRITE account or key, HELD
 * vault secret, reserved to {@code /datastore/edit} identities) and {@code read} (READ-ONLY, HELD too since
 * the review of 2026-11-14 — {@link HeldSecrets#DATASTORE_READ_LABEL} —, reserved to {@code /datastore/read}
 * identities;
 * the managed connection carries no copy of it). For a single-account engine (Neo4j Community), {@code read}
 * equals
 * {@code write} and is not sealed separately. Both also go into the Secret of the customer's namespace, owned
 * by the
 * StatefulSet. Never logged.
 *
 * <p>{@code admin} (lots 6 to 8, 2026-11-14): the engine's ADMINISTRATION account when it is not the write one
 * — OpenSearch's {@code admin}, Neo4j Enterprise's {@code neo4j}, Milvus's {@code root}. HELD secret
 * ({@link HeldSecrets#DATASTORE_ADMIN_LABEL}), which no identity receives: graal-api alone opens it, for
 * superuser
 * actions (draining on scale-down, lot 9). {@code null} when the write key already administers
 * (Qdrant) or when the engine has only one account (Neo4j Community).</p>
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
