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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;

public class X509CertificateDeserializer extends StdDeserializer<X509Certificate> {

    public X509CertificateDeserializer() {
        super(X509Certificate.class);
    }

    @Override
    public X509Certificate deserialize(JsonParser jsonParser, DeserializationContext deserializationContext) {
        try {
            KeyStore sslKeyStore = KeyStore.getInstance(CryptoUtils.PKCS_12, CryptoUtils.PLATFORM_PKCS12_PROVIDER);
            sslKeyStore.load(new ByteArrayInputStream(Base64.decode(jsonParser.getValueAsString())), CryptoUtils.KEYSTORE_PASSWORD);
            X509Certificate enrollmentCertificate = (X509Certificate) sslKeyStore.getCertificate(CryptoUtils.CERTIFICATE_NAME);
            return enrollmentCertificate;
        } catch (GeneralSecurityException | IOException e) {
            // S1 : serialize()/deserialize() ne declarent plus d'exception verifiee en Jackson 3.
            // KeyStore.load()/store() levent une IOException : elle est desormais capturee ici.
            throw new IllegalArgumentException("Certificat X509 illisible", e);
        }
    }
}
