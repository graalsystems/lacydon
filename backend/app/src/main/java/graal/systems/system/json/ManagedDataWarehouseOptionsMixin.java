package graal.systems.system.json;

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

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * {@code instance_type} of a MANAGED warehouse (Trino, Starburst…), as in the contract
 * ({@code ManagedOptions}). The field lives in {@code ManagedDataWarehouseOptions}, not in
 * {@code DataWarehouseOptions}: placed on the latter's mixin, the annotation applied to
 * nothing — the response returned {@code instanceType} and a received {@code instance_type} was ignored
 * (measured on 2026-10-02, {@code DatawarehouseHandlerTests#createTrinoDataWarehouse}).
 */
public abstract class ManagedDataWarehouseOptionsMixin {
    @JsonProperty("instance_type")
    private String instanceType;

    /** ADR 0100, lot 2: dedicated SQL engine, fields set by the server, NON_EMPTY additions. */
    @JsonProperty("host")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String host;

    @JsonProperty("port")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Integer port;

    @JsonProperty("tls_certificate")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String tlsCertificate;
}
