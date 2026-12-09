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
import com.fasterxml.jackson.annotation.JsonTypeName;

/** Le type {@code sql} (F3.3, lot L05). */
@JsonTypeName("sql")
public abstract class SqlOptionsMixin {

    @JsonProperty("datawarehouse_id")
    private String datawarehouseId;
    @JsonProperty("max_rows")
    private Integer maxRows;
}
