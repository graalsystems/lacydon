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
 * Ce qu'un RUN reçoit d'un magasin géré qu'il lie (ADR 0120 §4 : la liaison implicite d'un DAG low-code) : l'adresse
 * REST du moteur ({@code baseUrl}, {@code host}, {@code port}), le compte ({@code user}, vide pour une clé d'API Qdrant ;
 * {@code password} = mot de passe ou clé) et le certificat AUTO-SIGNÉ du magasin (PEM, public), que le run épingle.
 * Jamais journalisé avec son mot de passe.
 */
public record DataStoreRunAccount(String engine, String baseUrl, String host, int port, String user, String password, String certificate) {

    @Override
    public String toString() {
        return "DataStoreRunAccount[" + this.engine + ", " + this.host + ":" + this.port + ", " + this.user + "]";
    }
}
