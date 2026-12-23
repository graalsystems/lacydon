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
 * An address of a managed store, set by the server (ADR 0120): reachable INSIDE the cluster only
 * ({@code <service>.<namespace>.svc}), over TLS on the store's self-signed certificate ({@code
 * tls_certificate}).
 * {@code name}: {@code rest}, {@code grpc}, {@code bolt}…; {@code url}: the form a client takes as is.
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
