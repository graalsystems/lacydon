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
import graal.systems.system.CryptoUtils;
import org.bouncycastle.util.encoders.Base64;

import java.io.IOException;
import java.security.PrivateKey;

public class PrivateKeySerializer extends StdSerializer<PrivateKey> {

    private PrivateKeySerializer() {
        super(PrivateKey.class);
    }

    @Override
    public void serialize(PrivateKey privateKey, JsonGenerator jsonGenerator, SerializationContext serializerProvider) {
        jsonGenerator.writeString(CryptoUtils.PRIVATE_HEADER + Base64.toBase64String(privateKey.getEncoded()) + CryptoUtils.PRIVATE_FOOTER);
    }
}
