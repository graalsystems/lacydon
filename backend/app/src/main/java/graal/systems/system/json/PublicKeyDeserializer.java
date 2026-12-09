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

import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.deser.std.StdDeserializer;
import graal.systems.system.CryptoUtils;
import org.bouncycastle.util.encoders.Base64;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;

public class PublicKeyDeserializer extends StdDeserializer<PublicKey> {

    public PublicKeyDeserializer() {
        super(PublicKey.class);
    }

    @Override
    public PublicKey deserialize(JsonParser jsonParser, DeserializationContext deserializationContext) {
        try {
            KeyFactory factory = KeyFactory.getInstance(CryptoUtils.ALGORITHM);
            X509EncodedKeySpec pubKeySpec = new X509EncodedKeySpec(Base64.decode(jsonParser.getValueAsString()));
            PublicKey publicKey = factory.generatePublic(pubKeySpec);
            return publicKey;
        } catch (GeneralSecurityException e) {
            // S1 : deserialize() ne declare plus d'exception verifiee en Jackson 3 (seulement
            // JacksonException, non verifiee). L'IOException d'avant remontait de toute facon
            // au client comme une erreur de deserialisation.
            throw new IllegalArgumentException("Cle publique illisible", e);
        }
    }
}
