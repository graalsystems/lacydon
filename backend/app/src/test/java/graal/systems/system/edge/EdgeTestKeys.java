package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.Device;
import graal.systems.system.DeviceModes;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.pkcs.PKCS10CertificationRequest;
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequestBuilder;

import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Clés, CSR et enveloppes de TEST, générées à l'exécution (aucune clé dans le dépôt). */
final class EdgeTestKeys {

    private EdgeTestKeys() {
    }

    static KeyPair p256() {
        return ec("secp256r1");
    }

    static KeyPair ec(String curve) {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec(curve));
            return generator.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** La clé privée en PEM PKCS#8, comme GRAAL_EDGE_SIGNING_KEY la porterait. */
    static String pem(java.security.PrivateKey key) {
        try (StringWriter out = new StringWriter(); JcaPEMWriter writer = new JcaPEMWriter(out)) {
            writer.writeObject(new org.bouncycastle.util.io.pem.PemObject("PRIVATE KEY", key.getEncoded()));
            writer.flush();
            return out.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** La clé publique en PEM SPKI, comme GRAAL_EDGE_PREVIOUS_PUBLIC_KEYS la porterait. */
    static String publicPem(java.security.PublicKey key) {
        try (StringWriter out = new StringWriter(); JcaPEMWriter writer = new JcaPEMWriter(out)) {
            writer.writeObject(new org.bouncycastle.util.io.pem.PemObject("PUBLIC KEY", key.getEncoded()));
            writer.flush();
            return out.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Une CSR PEM signée par {@code signer} et portant la clé publique de {@code subject}. */
    static String csr(KeyPair subject, java.security.PrivateKey signer) {
        try {
            PKCS10CertificationRequest request = new JcaPKCS10CertificationRequestBuilder(new X500Name("CN=site-de-test"), subject.getPublic())
                    .build(new JcaContentSignerBuilder("SHA256withECDSA").build(signer));
            try (StringWriter out = new StringWriter(); JcaPEMWriter writer = new JcaPEMWriter(out)) {
                writer.writeObject(request);
                writer.flush();
                return out.toString();
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static Device agentDevice(String id, KeyPair keys) {
        Device device = new Device();
        device.setId(id);
        device.setTarget(DeviceModes.agentTarget());
        device.setPublicKey(keys.getPublic());
        return device;
    }

    /** Un message v1 du device, sérialisé (ce sont ces octets qui sont signés). */
    static byte[] message(String kind, String tenant, String device, Map<String, Object> body) {
        return message(UUID.randomUUID().toString(), kind, tenant, device, body);
    }

    static byte[] message(String id, String kind, String tenant, String device, Map<String, Object> body) {
        return message(id, kind, tenant, device, 1_760_000_000_000L, body);
    }

    /** {@code at} libre (un nombre, une chaîne, une valeur absurde) : l'heure que le device prétend. */
    static byte[] message(String id, String kind, String tenant, String device, Object at, Map<String, Object> body) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("v", 1);
        message.put("id", id);
        message.put("kind", kind);
        message.put("tenant", tenant);
        message.put("device", device);
        message.put("at", at);
        message.put("body", body);
        return EdgeJson.write(message);
    }

    /** L'enveloppe JSON signée par {@code key}, avec le {@code kid} de {@code kidOf}. */
    static byte[] envelope(byte[] payload, java.security.PrivateKey key, java.security.PublicKey kidOf) {
        return new EdgeEnvelope(payload, EdgeCrypto.sign(key, payload), EdgeCrypto.kid(kidOf)).toJson();
    }

    static String utf8(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
