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
import org.springframework.util.MimeType;

import java.io.IOException;

public class MimeTypeSerializer extends StdSerializer<MimeType> {

    protected MimeTypeSerializer() {
        super(MimeType.class);
    }

    @Override
    public void serialize(MimeType value, JsonGenerator jsonGenerator, SerializationContext provider) {
        jsonGenerator.writeString(value.toString());
    }
}
