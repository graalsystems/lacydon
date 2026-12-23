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
 * What a RUN receives from a managed store it binds (ADR 0120 §4: the implicit binding of a low-code DAG): the
 * engine's REST address ({@code baseUrl}, {@code host}, {@code port}), the account ({@code user}, empty for a
 * Qdrant
 * API key; {@code password} = password or key) and the store's SELF-SIGNED certificate (PEM, public), which
 * the run pins.
 * Never logged with its password.
 */
public record DataStoreRunAccount(String engine, String baseUrl, String host, int port, String user, String password, String certificate) {

    @Override
    public String toString() {
        return "DataStoreRunAccount[" + this.engine + ", " + this.host + ":" + this.port + ", " + this.user + "]";
    }
}
