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

import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ser.std.StdSerializer;
import org.springframework.util.unit.DataSize;

import java.io.IOException;

public class DataSizeSerializer extends StdSerializer<DataSize> {

    protected DataSizeSerializer() {
        super(DataSize.class);
    }

    @Override
    public void serialize(DataSize value, JsonGenerator jsonGenerator, SerializationContext provider) {
        jsonGenerator.writeString(value.toString());
    }
}
