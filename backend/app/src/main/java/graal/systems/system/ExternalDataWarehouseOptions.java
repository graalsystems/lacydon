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
     * Encryption of the connection: {@code disable}, {@code require} (encrypted, certificate not verified)
     * or {@code verify} (encrypted and verified by the JVM store). Absent: the driver's default
     * ({@code prefer} for PostgreSQL, verified TLS for SQL Server). Lot L07, 2026-10-10.
     */
    private String sslMode;
    /**
     * MANAGED engine only (ADR 0100): the instance type of the pod that graal deploys. No effect on an
     * external warehouse.
     */
    private String instanceType;
    /** MANAGED engine only: the volume size (Kubernetes quantity, {@code 10Gi} by default). */
    private String storageSize;
    /** MANAGED engine only: the volume's storage class; absent, the cluster's. */
    private String storageClass;
    /**
     * MANAGED engine only (ADR 0100, follow-up to lot 1, 2026-10-30), set by the SERVER: the self-signed certificate
     * (PEM, public) that graal generated for the database. graal-api pins it (chain and name, verify-full); a tenant
     * client can pin it too. Never read from a request body: erased at creation, a PATCH that
     * changes it is refused.
     */
    private String tlsCertificate;
    // No `type` field (2026-10-03): it is the polymorphic discriminator of DataWarehouseOptions
    // (@JsonTypeInfo property = "type"). The field of the same name, never read (the driver is chosen by
    // instanceof, ExternalJdbc), was written AFTER the discriminator, as null: a JSON round trip
    // lost the type, and every PATCH of an external warehouse came out as 500 (InvalidTypeIdException).
}
