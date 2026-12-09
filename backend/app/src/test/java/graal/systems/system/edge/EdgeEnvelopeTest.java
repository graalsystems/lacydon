package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Protocole v1 §3 : l'enveloppe signée, le {@code kid}, la clé de la plateforme. */
class EdgeEnvelopeTest {

    private final KeyPair device = EdgeTestKeys.p256();

    @Test
    @DisplayName("kid = 16 premiers hex du SHA-256 du SubjectPublicKeyInfo DER (forme nommée, celle de l'agent)")
    void kidIsTheSpkiDigestPrefix() {
        // Une clé du JDK s'encode déjà en courbe NOMMÉE : son DER est celui qu'écrit `cryptography`.
        String expected = HexFormat.of().formatHex(EdgeCrypto.sha256(this.device.getPublic().getEncoded())).substring(0, 16);
        assertThat(EdgeCrypto.kid(this.device.getPublic())).isEqualTo(expected).hasSize(16);
        // Relue par BouncyCastle (comme R2dbcDeviceRepositoryAdapterImpl) : même kid.
        assertThat(EdgeCrypto.canonicalSpki(this.device.getPublic())).isEqualTo(this.device.getPublic().getEncoded());
    }

    @Test
    @DisplayName("une enveloppe signée par le device se vérifie ; les octets falsifiés ne se vérifient plus")
    void validAndForgedEnvelopes() {
        byte[] payload = EdgeTestKeys.message("presence", "t1", "d1", Map.of("online", true));
        EdgeEnvelope envelope = EdgeEnvelope.parse(EdgeTestKeys.envelope(payload, this.device.getPrivate(), this.device.getPublic()));

        assertThat(EdgeCrypto.verify(this.device.getPublic(), envelope.payload(), envelope.sig())).isTrue();
        assertThat(envelope.kid()).isEqualTo(EdgeCrypto.kid(this.device.getPublic()));

        byte[] forged = envelope.payload().clone();
        forged[forged.length - 2] ^= 0x01;
        assertThat(EdgeCrypto.verify(this.device.getPublic(), forged, envelope.sig())).as("un octet changé").isFalse();
        KeyPair other = EdgeTestKeys.p256();
        assertThat(EdgeCrypto.verify(other.getPublic(), envelope.payload(), envelope.sig())).as("la clé d'un autre device").isFalse();
        assertThat(EdgeCrypto.verify(this.device.getPublic(), envelope.payload(), new byte[]{1, 2, 3})).as("signature illisible : faux, pas une exception").isFalse();
    }

    @Test
    @DisplayName("enveloppe illisible : ENVELOPE_INVALID (pas du JSON, champ absent, pas du base64, trop grosse)")
    void unreadableEnvelopes() {
        assertThatThrownBy(() -> EdgeEnvelope.parse("pas du json".getBytes())).hasMessageContaining("ENVELOPE_INVALID");
        assertThatThrownBy(() -> EdgeEnvelope.parse("{\"payload\":\"YQ==\",\"sig\":\"YQ==\"}".getBytes())).hasMessageContaining("ENVELOPE_INVALID");
        assertThatThrownBy(() -> EdgeEnvelope.parse("{\"payload\":\"%%%\",\"sig\":\"YQ==\",\"kid\":\"k\"}".getBytes())).hasMessageContaining("ENVELOPE_INVALID");
        assertThatThrownBy(() -> EdgeEnvelope.parse(new byte[EdgeEnvelope.MAX_BYTES + 1])).hasMessageContaining("ENVELOPE_INVALID");
    }

    @Test
    @DisplayName("la clé de plateforme se lit en PEM (avec des \\n littéraux), signe, et se liste avec son kid")
    void platformKeyLoadsSignsAndLists() {
        KeyPair platform = EdgeTestKeys.p256();
        String pem = EdgeTestKeys.pem(platform.getPrivate());
        EdgeKeys keys = EdgeKeys.load(pem.replace("\n", "\\n"), List.of());

        assertThat(keys.active()).isTrue();
        assertThat(keys.kid()).isEqualTo(EdgeCrypto.kid(platform.getPublic()));
        byte[] data = "commande".getBytes();
        assertThat(EdgeCrypto.verify(platform.getPublic(), data, keys.sign(data))).isTrue();
        assertThat(keys.listing()).singleElement().satisfies(entry -> {
            assertThat(entry.get("kid")).isEqualTo(keys.kid());
            assertThat(entry.get("public_key_pem")).startsWith("-----BEGIN PUBLIC KEY-----");
        });
        // Le PEM rendu se relit, et donne le même kid (l'agent recalcule le kid de platform_public_key).
        String body = keys.publicKeyPem().replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
        assertThat(HexFormat.of().formatHex(EdgeCrypto.sha256(Base64.getDecoder().decode(body))).substring(0, 16)).isEqualTo(keys.kid());
    }

    @Test
    @DisplayName("sans clé, ou clé illisible ou pas P-256 : mode agent COUPÉ, avec la raison, sans exception")
    void missingOrBadKeyDisablesTheAgentMode() {
        assertThat(EdgeKeys.load("", List.of()).active()).isFalse();
        assertThat(EdgeKeys.load("", List.of()).refusal()).hasValueSatisfying(r -> assertThat(r).contains("GRAAL_EDGE_SIGNING_KEY"));
        assertThat(EdgeKeys.load("<no value>", List.of()).active()).isFalse();
        assertThat(EdgeKeys.load("n'importe quoi", List.of()).refusal()).hasValueSatisfying(r -> assertThat(r).contains("unreadable"));
        KeyPair p384 = EdgeTestKeys.ec("secp384r1");
        assertThat(EdgeKeys.load(EdgeTestKeys.pem(p384.getPrivate()), List.of()).active()).as("P-384 refusée").isFalse();
    }

    @Test
    @DisplayName("rotation : une ancienne clé publique reste listée après la courante")
    void previousKeysAreListed() {
        KeyPair current = EdgeTestKeys.p256();
        KeyPair previous = EdgeTestKeys.p256();
        EdgeKeys keys = EdgeKeys.load(EdgeTestKeys.pem(current.getPrivate()), List.of(EdgeCrypto.toPem(previous.getPublic())));
        assertThat(keys.listing()).extracting(m -> m.get("kid"))
                .containsExactly(EdgeCrypto.kid(current.getPublic()), EdgeCrypto.kid(previous.getPublic()));
    }
}
