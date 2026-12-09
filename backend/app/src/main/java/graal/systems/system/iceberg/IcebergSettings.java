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
 * La configuration de la façade REST Iceberg ({@code graal.iceberg.*}, ADR 0029).
 *
 * @param jdbcUrl          le catalogue JDBC (base {@code iceberg} du PostgreSQL de graal) ; vide = façade coupée (501)
 * @param catalogName      {@code catalog_name} des lignes du catalogue : le MÊME que Trino ({@code graal})
 * @param warehouse        {@code s3://<bucket>/[préfixe]} des tables
 * @param s3Endpoint       le S3 tel que graal-api le joint
 * @param s3PublicEndpoint le S3 tel qu'un run le joint (rendu dans la configuration de table)
 * @param apiUrl           l'URL de graal-api vue d'un run (préfixe de la façade et du signataire)
 */
public record IcebergSettings(String jdbcUrl, String jdbcUser, String jdbcPassword, String catalogName,
                              String warehouse, String s3Endpoint, String s3PublicEndpoint, String s3Region,
                              String s3AccessKey, String s3SecretKey, String apiUrl) {
}
