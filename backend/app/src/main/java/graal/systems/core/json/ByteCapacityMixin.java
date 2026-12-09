package graal.systems.core.json;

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

import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonSerialize;
import org.springframework.util.unit.DataSize;

public abstract class ByteCapacityMixin {

    @JsonDeserialize(using = DataSizeDeserializer.class)
    @JsonSerialize(using = DataSizeSerializer.class)
    private DataSize min;

    @JsonDeserialize(using = DataSizeDeserializer.class)
    @JsonSerialize(using = DataSizeSerializer.class)
    private DataSize max;

    @JsonDeserialize(using = DataSizeDeserializer.class)
    @JsonSerialize(using = DataSizeSerializer.class)
    private DataSize current;
}
