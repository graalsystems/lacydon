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

/** {@code ssl_mode} (lot L07, 2026-10-10): NON_EMPTY addition, a warehouse that does not set it is written as before. */
public abstract class ExternalDataWarehouseOptionsMixin {

    @JsonProperty("ssl_mode")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String sslMode;

    /** ADR 0100: managed engines, NON_EMPTY additions. */
    @JsonProperty("instance_type")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String instanceType;

    @JsonProperty("storage_size")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String storageSize;

    @JsonProperty("storage_class")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String storageClass;

    /** ADR 0100, follow-up to lot 1: certificate of a managed database, set by the server, NON_EMPTY addition. */
    @JsonProperty("tls_certificate")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String tlsCertificate;
}
