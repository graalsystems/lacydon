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
import org.springframework.util.MimeType;

import java.io.IOException;

public class MimeTypeDeserializer extends StdDeserializer<MimeType> {

    protected MimeTypeDeserializer() {
        super(MimeType.class);
    }

    @Override
    public MimeType deserialize(JsonParser jsonParser, DeserializationContext ctxt) {
        return MimeType.valueOf(jsonParser.getValueAsString());
    }
}
