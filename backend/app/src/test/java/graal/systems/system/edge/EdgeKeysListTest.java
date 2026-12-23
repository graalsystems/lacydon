package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.PublicKey;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code GET /api/v1/edge/keys} (protocol v1 §3.1): a §3 envelope of {@code kind: keys}, signed by the
 * key that ENDORSES ({@code GRAAL_EDGE_ENDORSING_KEY}, the old one during a rotation) or, failing that, by the
 * current key; full list; the {@code kid} of each entry = fingerprint of ITS key.
 */
class EdgeKeysListTest {

    static final Instant AT = Instant.parse("2026-10-19T10:00:00Z");
    /** The vector rendered by the backend, which the agent verifies with {@code verify_key_list} (devices/agent). */
    static final Path VECTOR = Path.of("src/test/resources/edge/keys-vector.json");

    /** Opens the envelope like the agent: signature by the key of {@code kid}, among {@code trusted}. */
    static JsonNode open(byte[] json, Map<String, PublicKey> trusted) {
        JsonNode envelope = EdgeJson.read(json);
        String kid = envelope.path("kid").asString();
        assertThat(trusted).as("approved signer").containsKey(kid);
        byte[] payload = Base64.getDecoder().decode(envelope.path("payload").asString());
        assertThat(EdgeCrypto.verify(trusted.get(kid), payload, Base64.getDecoder().decode(envelope.path("sig").asString())))
                .as("signature over the payload bytes").isTrue();
        return EdgeJson.read(payload);
    }

    static void checkEntries(JsonNode message) throws Exception {
        for (JsonNode entry : message.path("body").path("keys")) {
            PublicKey key = EdgeKeys.parsePublicKey(entry.path("public_key_pem").asString());
            assertThat(EdgeCrypto.kid(key)).as("kid ↔ key").isEqualTo(entry.path("kid").asString());
        }
    }

    @Test
    @DisplayName("without an endorsement key: signed by the current key, kind keys, v 1, id UUID, at = signing time, kid ↔ key")
    void signedByTheCurrentKey() throws Exception {
        KeyPair current = EdgeTestKeys.p256();
        EdgeKeys keys = EdgeKeys.load(EdgeTestKeys.pem(current.getPrivate()), List.of());

        JsonNode message = open(keys.signedListing(UUID.randomUUID().toString(), AT).toJson(), Map.of(keys.kid(), current.getPublic()));

        assertThat(message.path("v").asInt()).isEqualTo(1);
        assertThat(message.path("kind").asString()).isEqualTo("keys");
        assertThat(message.path("at").asLong()).isEqualTo(AT.toEpochMilli());
        assertThat(EdgeEventConsumer.isUuid(message.path("id").asString())).isTrue();
        assertThat(message.has("tenant") || message.has("device")).as("valid for the whole platform").isFalse();
        assertThat(message.path("body").path("keys")).hasSize(1);
        assertThat(message.path("body").path("keys").get(0).path("kid").asString()).isEqualTo(keys.kid());
        checkEntries(message);
    }

    @Test
    @DisplayName("rotation: the old key ENDORSES the list (new + old); commands stay signed by the new one")
    void theEndorsingKeySignsOnlyTheList() throws Exception {
        KeyPair previous = EdgeTestKeys.p256();
        KeyPair current = EdgeTestKeys.p256();
        EdgeKeys keys = EdgeKeys.load(EdgeTestKeys.pem(current.getPrivate()), List.of(), EdgeTestKeys.pem(previous.getPrivate()));
        String oldKid = EdgeCrypto.kid(previous.getPublic());

        byte[] envelope = keys.signedListing(UUID.randomUUID().toString(), AT).toJson();
        assertThat(EdgeJson.read(envelope).path("kid").asString()).isEqualTo(oldKid).isEqualTo(keys.listSignerKid());
        JsonNode message = open(envelope, Map.of(oldKid, previous.getPublic()));
        assertThat(message.path("body").path("keys")).extracting(e -> e.path("kid").asString()).containsExactly(keys.kid(), oldKid);
        checkEntries(message);
        EdgeEnvelope parsed = EdgeEnvelope.parse(envelope);
        assertThat(EdgeCrypto.verify(current.getPublic(), parsed.payload(), parsed.sig())).as("not signed by the new one").isFalse();

        byte[] command = "{\"kind\":\"run\"}".getBytes(StandardCharsets.UTF_8);
        assertThat(keys.kid()).isEqualTo(EdgeCrypto.kid(current.getPublic()));
        assertThat(EdgeCrypto.verify(current.getPublic(), command, keys.sign(command))).as("command: the current key").isTrue();
        assertThat(EdgeCrypto.verify(previous.getPublic(), command, keys.sign(command))).as("never the old one").isFalse();
        assertThat(EdgeEnvelope.sign(keys, command).kid()).isEqualTo(keys.kid());
    }

    @Test
    @DisplayName("leak of the old key (§3.1): it signs the list {new} without appearing in it, even when listed in previous-public-keys")
    void aLeakedEndorsingKeySignsTheListWithoutBeingListed() throws Exception {
        KeyPair leaked = EdgeTestKeys.p256();
        KeyPair current = EdgeTestKeys.p256();
        String oldKid = EdgeCrypto.kid(leaked.getPublic());
        EdgeKeys keys = EdgeKeys.load(EdgeTestKeys.pem(current.getPrivate()), List.of(EdgeTestKeys.publicPem(leaked.getPublic())),
                EdgeTestKeys.pem(leaked.getPrivate()), true);

        byte[] envelope = keys.signedListing(UUID.randomUUID().toString(), AT).toJson();
        assertThat(EdgeJson.read(envelope).path("kid").asString()).isEqualTo(oldKid).isEqualTo(keys.listSignerKid());
        JsonNode message = open(envelope, Map.of(oldKid, leaked.getPublic()));
        assertThat(message.path("body").path("keys")).extracting(e -> e.path("kid").asString()).containsExactly(keys.kid());
        checkEntries(message);
        assertThat(keys.listing()).hasSize(1);
        byte[] command = "{\"kind\":\"run\"}".getBytes(StandardCharsets.UTF_8);
        assertThat(EdgeCrypto.verify(current.getPublic(), command, keys.sign(command))).isTrue();
    }

    @Test
    @DisplayName("revoked: the leaked key equal to the current one disables agent mode; absent or unreadable, nothing more is listed")
    void aRevokedEndorsingKeyNeverRelistsTheLeakedKey() {
        KeyPair current = EdgeTestKeys.p256();
        EdgeKeys same = EdgeKeys.load(EdgeTestKeys.pem(current.getPrivate()), List.of(), EdgeTestKeys.pem(current.getPrivate()), true);
        assertThat(same.active()).isFalse();
        assertThat(same.refusal()).hasValueSatisfying(r -> assertThat(r).contains("revoked"));

        for (String missing : new String[]{null, "", "<no value>", "not a key"}) {
            EdgeKeys keys = EdgeKeys.load(EdgeTestKeys.pem(current.getPrivate()), List.of(), missing, true);
            assertThat(keys.active()).isTrue();
            assertThat(keys.listSignerKid()).isEqualTo(keys.kid());
            assertThat(keys.listing()).extracting(e -> e.get("kid")).containsExactly(keys.kid());
            assertThat(keys.endorsingRevoked()).isFalse();
        }

        KeyPair leaked = EdgeTestKeys.p256();
        EdgeKeys revoked = EdgeKeys.load(EdgeTestKeys.pem(current.getPrivate()), List.of(), EdgeTestKeys.pem(leaked.getPrivate()), true);
        assertThat(revoked.endorsingRevoked()).isTrue();
        EdgeKeys kept = EdgeKeys.load(EdgeTestKeys.pem(current.getPrivate()), List.of(), EdgeTestKeys.pem(leaked.getPrivate()), false);
        assertThat(kept.endorsingRevoked()).isFalse();
        assertThat(kept.listing()).hasSize(2);
    }

    @Test
    @DisplayName("endorsement key unreadable or equal to the current one: the current one signs the list, agent mode stays active")
    void aBadEndorsingKeyFallsBack() {
        KeyPair current = EdgeTestKeys.p256();
        EdgeKeys unreadable = EdgeKeys.load(EdgeTestKeys.pem(current.getPrivate()), List.of(), "not a key");
        assertThat(unreadable.active()).isTrue();
        assertThat(unreadable.listSignerKid()).isEqualTo(unreadable.kid());
        EdgeKeys same = EdgeKeys.load(EdgeTestKeys.pem(current.getPrivate()), List.of(), EdgeTestKeys.pem(current.getPrivate()));
        assertThat(same.listSignerKid()).isEqualTo(same.kid());
        assertThat(same.listing()).hasSize(1);
    }

    @Test
    @DisplayName("GET /edge/keys: the envelope and the keys field in clear; same response for 1 min, re-signed after")
    void theHandlerCachesLessThanFiveMinutes() {
        KeyPair current = EdgeTestKeys.p256();
        EdgeKeys keys = EdgeKeys.load(EdgeTestKeys.pem(current.getPrivate()), List.of());
        AtomicReference<Instant> now = new AtomicReference<>(AT);
        EdgeHandler handler = new EdgeHandler(null, keys, EdgeSettings.defaults(), null, null, now::get);

        String first = handler.signedKeys();
        JsonNode body = EdgeJson.read(first);
        assertThat(body.path("keys").get(0).path("kid").asString()).isEqualTo(keys.kid());
        assertThat(open(first.getBytes(StandardCharsets.UTF_8), Map.of(keys.kid(), current.getPublic())).path("at").asLong()).isEqualTo(AT.toEpochMilli());
        now.set(AT.plusSeconds(59));
        assertThat(handler.signedKeys()).isEqualTo(first);
        now.set(AT.plusSeconds(61));
        assertThat(open(handler.signedKeys().getBytes(StandardCharsets.UTF_8), Map.of(keys.kid(), current.getPublic())).path("at").asLong())
                .isEqualTo(AT.plusSeconds(61).toEpochMilli());
        assertThat(EdgeHandler.KEYS_CACHE).isLessThan(java.time.Duration.ofMinutes(5));
    }

    /**
     * The {@code keys-vector.json} vector: produced by THIS backend (rotation: the old key endorses), read back here
     * on every build, and verified agent side by {@code verify_key_list}. To regenerate it:
     * {@code ./mvnw -pl app test -Dtest=EdgeKeysListTest -Dedge.keys.vector.write=true} (from backend/).
     */
    @Test
    @DisplayName("test vector shared with the agent: envelope opened by the anchor key, kind keys, kid ↔ key")
    void theSharedVectorVerifies() throws Exception {
        if (Boolean.getBoolean("edge.keys.vector.write")) {
            KeyPair previous = EdgeTestKeys.p256();
            KeyPair current = EdgeTestKeys.p256();
            EdgeKeys keys = EdgeKeys.load(EdgeTestKeys.pem(current.getPrivate()), List.of(), EdgeTestKeys.pem(previous.getPrivate()));
            EdgeHandler handler = new EdgeHandler(null, keys, EdgeSettings.defaults(), null, null, () -> AT);
            Map<String, Object> vector = new LinkedHashMap<>();
            vector.put("description", "GET /api/v1/edge/keys rendered by graal-api (EdgeKeysListTest): rotation, the anchor key "
                    + "(old) endorses the list {new, old}. TEST keys, with no value.");
            vector.put("trusted", Map.of(EdgeCrypto.kid(previous.getPublic()), EdgeCrypto.toPem(previous.getPublic())));
            vector.put("response", EdgeJson.read(handler.signedKeys()));
            vector.put("expected", Map.of("at", AT.toEpochMilli(), "signer_kid", EdgeCrypto.kid(previous.getPublic()),
                    "kids", List.of(keys.kid(), EdgeCrypto.kid(previous.getPublic()))));
            Files.createDirectories(VECTOR.getParent());
            Files.writeString(VECTOR, EdgeJson.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(vector) + "\n");
        }
        JsonNode vector = EdgeJson.read(Files.readAllBytes(VECTOR));
        Map<String, PublicKey> trusted = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> e : vector.path("trusted").properties()) {
            trusted.put(e.getKey(), EdgeKeys.parsePublicKey(e.getValue().asString()));
            assertThat(EdgeCrypto.kid(trusted.get(e.getKey()))).isEqualTo(e.getKey());
        }
        JsonNode response = vector.path("response");
        JsonNode message = open(EdgeJson.write(Map.of("payload", response.path("payload").asString(), "sig", response.path("sig").asString(),
                "kid", response.path("kid").asString())), trusted);
        assertThat(message.path("kind").asString()).isEqualTo("keys");
        assertThat(message.path("at").asLong()).isEqualTo(vector.path("expected").path("at").asLong());
        assertThat(response.path("kid").asString()).isEqualTo(vector.path("expected").path("signer_kid").asString());
        assertThat(message.path("body").path("keys")).extracting(k -> k.path("kid").asString())
                .containsExactlyElementsOf(vector.path("expected").path("kids").valueStream().map(JsonNode::asString).toList());
        checkEntries(message);
    }
}
