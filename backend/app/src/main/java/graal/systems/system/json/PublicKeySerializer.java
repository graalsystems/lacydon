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

import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ser.std.StdSerializer;
import org.bouncycastle.util.encoders.Base64;

import java.io.IOException;
import java.security.PublicKey;

public class PublicKeySerializer extends StdSerializer<PublicKey> {

    public PublicKeySerializer() {
        super(PublicKey.class);
    }

    @Override
    public void serialize(PublicKey publicKey, JsonGenerator jsonGenerator, SerializationContext serializerProvider) {
        jsonGenerator.writeString(Base64.toBase64String(publicKey.getEncoded()));
    }
}
