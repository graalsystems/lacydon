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

/** Protocol v1 §3: the signed envelope, the {@code kid}, the platform key. */
class EdgeEnvelopeTest {

    private final KeyPair device = EdgeTestKeys.p256();

    @Test
    @DisplayName("kid = first 16 hex chars of the SHA-256 of the DER SubjectPublicKeyInfo (named form, the agent's)")
    void kidIsTheSpkiDigestPrefix() {
        // A JDK key already encodes as a NAMED curve: its DER is the one `cryptography` writes.
        String expected = HexFormat.of().formatHex(EdgeCrypto.sha256(this.device.getPublic().getEncoded())).substring(0, 16);
        assertThat(EdgeCrypto.kid(this.device.getPublic())).isEqualTo(expected).hasSize(16);
        // Read back by BouncyCastle (like R2dbcDeviceRepositoryAdapterImpl): same kid.
        assertThat(EdgeCrypto.canonicalSpki(this.device.getPublic())).isEqualTo(this.device.getPublic().getEncoded());
    }

    @Test
    @DisplayName("an envelope signed by the device verifies; falsified bytes no longer verify")
    void validAndForgedEnvelopes() {
        byte[] payload = EdgeTestKeys.message("presence", "t1", "d1", Map.of("online", true));
        EdgeEnvelope envelope = EdgeEnvelope.parse(EdgeTestKeys.envelope(payload, this.device.getPrivate(), this.device.getPublic()));

        assertThat(EdgeCrypto.verify(this.device.getPublic(), envelope.payload(), envelope.sig())).isTrue();
        assertThat(envelope.kid()).isEqualTo(EdgeCrypto.kid(this.device.getPublic()));

        byte[] forged = envelope.payload().clone();
        forged[forged.length - 2] ^= 0x01;
        assertThat(EdgeCrypto.verify(this.device.getPublic(), forged, envelope.sig())).as("one byte changed").isFalse();
        KeyPair other = EdgeTestKeys.p256();
        assertThat(EdgeCrypto.verify(other.getPublic(), envelope.payload(), envelope.sig())).as("the key of another device").isFalse();
        assertThat(EdgeCrypto.verify(this.device.getPublic(), envelope.payload(), new byte[]{1, 2, 3})).as("unreadable signature: false, not an exception").isFalse();
    }

    @Test
    @DisplayName("unreadable envelope: ENVELOPE_INVALID (not JSON, missing field, not base64, too large)")
    void unreadableEnvelopes() {
        assertThatThrownBy(() -> EdgeEnvelope.parse("not json".getBytes())).hasMessageContaining("ENVELOPE_INVALID");
        assertThatThrownBy(() -> EdgeEnvelope.parse("{\"payload\":\"YQ==\",\"sig\":\"YQ==\"}".getBytes())).hasMessageContaining("ENVELOPE_INVALID");
        assertThatThrownBy(() -> EdgeEnvelope.parse("{\"payload\":\"%%%\",\"sig\":\"YQ==\",\"kid\":\"k\"}".getBytes())).hasMessageContaining("ENVELOPE_INVALID");
        assertThatThrownBy(() -> EdgeEnvelope.parse(new byte[EdgeEnvelope.MAX_BYTES + 1])).hasMessageContaining("ENVELOPE_INVALID");
    }

    @Test
    @DisplayName("the platform key is read as PEM (with literal \\n), signs, and is listed with its kid")
    void platformKeyLoadsSignsAndLists() {
        KeyPair platform = EdgeTestKeys.p256();
        String pem = EdgeTestKeys.pem(platform.getPrivate());
        EdgeKeys keys = EdgeKeys.load(pem.replace("\n", "\\n"), List.of());

        assertThat(keys.active()).isTrue();
        assertThat(keys.kid()).isEqualTo(EdgeCrypto.kid(platform.getPublic()));
        byte[] data = "command".getBytes();
        assertThat(EdgeCrypto.verify(platform.getPublic(), data, keys.sign(data))).isTrue();
        assertThat(keys.listing()).singleElement().satisfies(entry -> {
            assertThat(entry.get("kid")).isEqualTo(keys.kid());
            assertThat(entry.get("public_key_pem")).startsWith("-----BEGIN PUBLIC KEY-----");
        });
        // The returned PEM reads back, and gives the same kid (the agent recomputes the kid of platform_public_key).
        String body = keys.publicKeyPem().replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
        assertThat(HexFormat.of().formatHex(EdgeCrypto.sha256(Base64.getDecoder().decode(body))).substring(0, 16)).isEqualTo(keys.kid());
    }

    @Test
    @DisplayName("without a key, or an unreadable or non-P-256 key: agent mode DISABLED, with the reason, without an exception")
    void missingOrBadKeyDisablesTheAgentMode() {
        assertThat(EdgeKeys.load("", List.of()).active()).isFalse();
        assertThat(EdgeKeys.load("", List.of()).refusal()).hasValueSatisfying(r -> assertThat(r).contains("GRAAL_EDGE_SIGNING_KEY"));
        assertThat(EdgeKeys.load("<no value>", List.of()).active()).isFalse();
        assertThat(EdgeKeys.load("anything at all", List.of()).refusal()).hasValueSatisfying(r -> assertThat(r).contains("unreadable"));
        KeyPair p384 = EdgeTestKeys.ec("secp384r1");
        assertThat(EdgeKeys.load(EdgeTestKeys.pem(p384.getPrivate()), List.of()).active()).as("P-384 refused").isFalse();
    }

    @Test
    @DisplayName("rotation: an old public key stays listed after the current one")
    void previousKeysAreListed() {
        KeyPair current = EdgeTestKeys.p256();
        KeyPair previous = EdgeTestKeys.p256();
        EdgeKeys keys = EdgeKeys.load(EdgeTestKeys.pem(current.getPrivate()), List.of(EdgeCrypto.toPem(previous.getPublic())));
        assertThat(keys.listing()).extracting(m -> m.get("kid"))
                .containsExactly(EdgeCrypto.kid(current.getPublic()), EdgeCrypto.kid(previous.getPublic()));
    }
}
