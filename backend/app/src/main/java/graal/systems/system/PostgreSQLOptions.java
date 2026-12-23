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

import lombok.Data;

@Data
public class PostgreSQLOptions extends ExternalDataWarehouseOptions {

    /**
     * MANAGED engine only: {@value #ENGINE_ZALANDO} = a Zalando cluster adopted as standby (ADR 0119); absent = the
     * StatefulSet.
     */
    public static final String ENGINE_ZALANDO = "zalando";

    private String engine;

    /** Adopted cluster only: what is needed to follow the source cluster (never a secret: a reference to the vault). */
    private AdoptOptions adopt;

    /** Adopted cluster only, set by the SERVER: true until promotion (read-only). Never read from a body. */
    private Boolean standby;

    /** True for a managed warehouse whose engine is an adopted Zalando cluster. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isAdopted() {
        return ENGINE_ZALANDO.equals(engine);
    }
}
