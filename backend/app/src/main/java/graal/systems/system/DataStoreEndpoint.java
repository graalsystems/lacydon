package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.AllArgsConstructor;

import java.io.Serializable;

/**
 * Une adresse d'un magasin géré, posée par le serveur (ADR 0120) : joignable DANS le cluster seulement
 * ({@code <service>.<namespace>.svc}), en TLS sur le certificat auto-signé du magasin ({@code tls_certificate}).
 * {@code name} : {@code rest}, {@code grpc}, {@code bolt}… ; {@code url} : la forme qu'un client prend telle quelle.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class DataStoreEndpoint implements Serializable {
    private String name;
    private String protocol;
    private String host;
    private Integer port;
    private String url;
}
