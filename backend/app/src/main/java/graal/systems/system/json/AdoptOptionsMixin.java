package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * {@code options.adopt} d'un entrepôt géré (ADR 0119) : clés snake_case du contrat. Sans ce mixin, l'entrée
 * {@code credentials_secret_id} était IGNORÉE en silence et la création répondait 400 MISSING_PARAMETER (mesuré sur dev
 * le 2026-11-15, premier {@code dev.py --adopter}).
 */
public abstract class AdoptOptionsMixin {

    @JsonProperty("credentials_secret_id")
    private String credentialsSecretId;

    @JsonProperty("s3_wal_path")
    private String s3WalPath;

    @JsonProperty("s3_endpoint")
    private String s3Endpoint;

    @JsonProperty("s3_region")
    private String s3Region;

    @JsonProperty("source_version")
    private String sourceVersion;

    @JsonProperty("parameters")
    private java.util.Map<String, String> parameters;

    @JsonProperty("client_namespaces")
    private java.util.List<String> clientNamespaces;

    @JsonProperty("backup_secret")
    private String backupSecret;
}
