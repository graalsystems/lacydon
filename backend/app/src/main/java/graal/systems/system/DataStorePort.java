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
 * Un port d'un magasin géré (ADR 0120 §2) : {@code peer} faux = port CLIENT (graal-api, runs du locataire, pods membres
 * {@code graal.systems/datastore-client}) ; vrai = port entre MEMBRES du magasin seulement (Raft, transport).
 */
public record DataStorePort(String name, int port, boolean peer) {
}
