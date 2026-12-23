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
 * {@code options.adopt} of a managed warehouse (ADR 0119): snake_case keys of the contract. Without this
 * mixin, the
 * {@code credentials_secret_id} entry was silently IGNORED and creation answered 400 MISSING_PARAMETER
 * (measured on dev
 * on 2026-11-15, first {@code dev.py --adopter}).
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
