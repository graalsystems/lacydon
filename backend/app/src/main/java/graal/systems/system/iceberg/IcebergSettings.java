package graal.systems.system.iceberg;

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

/**
 * The configuration of the Iceberg REST facade ({@code graal.iceberg.*}, ADR 0029).
 *
 * @param jdbcUrl          the JDBC catalog ({@code iceberg} database of graal's PostgreSQL); empty = facade
 *   off (501)
 * @param catalogName      {@code catalog_name} of the catalog rows: the SAME as Trino's ({@code graal})
 * @param warehouse        {@code s3://<bucket>/[prefix]} of the tables
 * @param s3Endpoint       the S3 as graal-api reaches it
 * @param s3PublicEndpoint the S3 as a run reaches it (returned in the table configuration)
 * @param apiUrl           the graal-api URL seen from a run (prefix of the facade and of the signer)
 */
public record IcebergSettings(String jdbcUrl, String jdbcUser, String jdbcPassword, String catalogName,
                              String warehouse, String s3Endpoint, String s3PublicEndpoint, String s3Region,
                              String s3AccessKey, String s3SecretKey, String apiUrl) {
}
