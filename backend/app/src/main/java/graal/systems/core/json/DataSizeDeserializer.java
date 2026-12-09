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

import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.deser.std.StdDeserializer;
import org.springframework.util.unit.DataSize;

import java.io.IOException;

public class DataSizeDeserializer extends StdDeserializer<DataSize> {

    protected DataSizeDeserializer() {
        super(DataSize.class);
    }

    @Override
    public DataSize deserialize(JsonParser jsonParser, DeserializationContext ctxt) {
        return DataSize.parse(jsonParser.getValueAsString());
    }
}
