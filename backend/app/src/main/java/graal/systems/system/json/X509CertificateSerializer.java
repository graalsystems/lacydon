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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;

public class X509CertificateSerializer extends StdSerializer<X509Certificate> {

    public X509CertificateSerializer() {
        super(X509Certificate.class);
    }

    @Override
    public void serialize(X509Certificate certificate, JsonGenerator jsonGenerator, SerializationContext serializerProvider) {
        try {
            KeyStore sslKeyStore = KeyStore.getInstance(CryptoUtils.PKCS_12, CryptoUtils.PLATFORM_PKCS12_PROVIDER);
            sslKeyStore.load(null, null);
            sslKeyStore.setCertificateEntry(CryptoUtils.CERTIFICATE_NAME, certificate);
            ByteArrayOutputStream keyStoreOs = new ByteArrayOutputStream();
            sslKeyStore.store(keyStoreOs, null); // sans mot de passe : ni chiffrement (illusoire avec un mot de passe vide) ni itérations (ADR 0027)
            jsonGenerator.writeString(Base64.toBase64String(keyStoreOs.toByteArray()));
        } catch (GeneralSecurityException | IOException e) {
            // S1 : serialize()/deserialize() ne declarent plus d'exception verifiee en Jackson 3.
            // KeyStore.load()/store() levent une IOException : elle est desormais capturee ici.
            throw new IllegalArgumentException("Certificat X509 non serialisable", e);
        }
    }
}
