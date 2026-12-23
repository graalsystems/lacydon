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
 * A port of a managed store (ADR 0120 §2): {@code peer} false = CLIENT port (graal-api, tenant runs, member pods
 * {@code graal.systems/datastore-client}); true = port between MEMBERS of the store only (Raft, transport).
 */
public record DataStorePort(String name, int port, boolean peer) {
}
