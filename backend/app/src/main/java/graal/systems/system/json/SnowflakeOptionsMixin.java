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
import com.fasterxml.jackson.annotation.JsonTypeName;

/** ADR 0094 (2026-10-27) : ajouts NON_EMPTY — un entrepôt Snowflake qui ne les pose pas s'écrit comme avant. */
@JsonTypeName("snowflake")
public abstract class SnowflakeOptionsMixin {

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String account;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String warehouse;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String role;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String authentication;
}
