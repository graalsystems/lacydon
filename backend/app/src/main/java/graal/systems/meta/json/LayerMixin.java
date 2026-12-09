package graal.systems.meta.json;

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

import com.fasterxml.jackson.annotation.JsonProperty;
import graal.systems.core.ProductType;

public abstract class LayerMixin {

    @JsonProperty("technical_name")
    private String technicalName;
}
