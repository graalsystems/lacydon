package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** {@code ssl_mode} (lot L07, 2026-10-10) : ajout NON_EMPTY, l'entrepôt qui ne le pose pas s'écrit comme avant. */
public abstract class ExternalDataWarehouseOptionsMixin {

    @JsonProperty("ssl_mode")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String sslMode;

    /** ADR 0100 : moteurs gérés, ajouts NON_EMPTY. */
    @JsonProperty("instance_type")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String instanceType;

    @JsonProperty("storage_size")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String storageSize;

    @JsonProperty("storage_class")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String storageClass;

    /** ADR 0100, suite du lot 1 : certificat d'une base gérée, posé par le serveur, ajout NON_EMPTY. */
    @JsonProperty("tls_certificate")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String tlsCertificate;
}
