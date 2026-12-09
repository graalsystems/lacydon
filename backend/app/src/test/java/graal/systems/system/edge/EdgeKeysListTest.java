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
 * {@code GET /api/v1/edge/keys} (protocole v1 §3.1) : une enveloppe §3 de {@code kind: keys}, signée par la
 * clé qui ENDOSSE ({@code GRAAL_EDGE_ENDORSING_KEY}, l'ancienne pendant une rotation) ou, à défaut, par la
 * clé courante ; liste complète ; {@code kid} de chaque entrée = empreinte de SA clé.
 */
class EdgeKeysListTest {

    static final Instant AT = Instant.parse("2026-10-19T10:00:00Z");
    /** Le vecteur rendu par le backend, que l'agent vérifie avec {@code verify_key_list} (devices/agent). */
    static final Path VECTOR = Path.of("src/test/resources/edge/keys-vector.json");

    /** Ouvre l'enveloppe comme l'agent : signature par la clé de {@code kid}, parmi {@code trusted}. */
    static JsonNode open(byte[] json, Map<String, PublicKey> trusted) {
        JsonNode envelope = EdgeJson.read(json);
        String kid = envelope.path("kid").asString();
        assertThat(trusted).as("signataire approuvé").containsKey(kid);
        byte[] payload = Base64.getDecoder().decode(envelope.path("payload").asString());
        assertThat(EdgeCrypto.verify(trusted.get(kid), payload, Base64.getDecoder().decode(envelope.path("sig").asString())))
                .as("signature sur les octets du payload").isTrue();
        return EdgeJson.read(payload);
    }

    static void checkEntries(JsonNode message) throws Exception {
        for (JsonNode entry : message.path("body").path("keys")) {
            PublicKey key = EdgeKeys.parsePublicKey(entry.path("public_key_pem").asString());
            assertThat(EdgeCrypto.kid(key)).as("kid ↔ clé").isEqualTo(entry.path("kid").asString());
        }
    }

    @Test
    @DisplayName("sans clé d'endossement : signée par la clé courante, kind keys, v 1, id UUID, at = heure de signature, kid ↔ clé")
    void signedByTheCurrentKey() throws Exception {
        KeyPair current = EdgeTestKeys.p256();
        EdgeKeys keys = EdgeKeys.load(EdgeTestKeys.pem(current.getPrivate()), List.of());

        JsonNode message = open(keys.signedListing(UUID.randomUUID().toString(), AT).toJson(), Map.of(keys.kid(), current.getPublic()));

        assertThat(message.path("v").asInt()).isEqualTo(1);
        assertThat(message.path("kind").asString()).isEqualTo("keys");
        assertThat(message.path("at").asLong()).isEqualTo(AT.toEpochMilli());
        assertThat(EdgeEventConsumer.isUuid(message.path("id").asString())).isTrue();
        assertThat(message.has("tenant") || message.has("device")).as("vaut pour toute la plateforme").isFalse();
        assertThat(message.path("body").path("keys")).hasSize(1);
        assertThat(message.path("body").path("keys").get(0).path("kid").asString()).isEqualTo(keys.kid());
        checkEntries(message);
    }

    @Test
    @DisplayName("rotation : l'ancienne clé ENDOSSE la liste (nouvelle + ancienne) ; les commandes restent signées par la nouvelle")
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
        assertThat(EdgeCrypto.verify(current.getPublic(), parsed.payload(), parsed.sig())).as("pas signée par la nouvelle").isFalse();

        byte[] command = "{\"kind\":\"run\"}".getBytes(StandardCharsets.UTF_8);
        assertThat(keys.kid()).isEqualTo(EdgeCrypto.kid(current.getPublic()));
        assertThat(EdgeCrypto.verify(current.getPublic(), command, keys.sign(command))).as("commande : la clé courante").isTrue();
        assertThat(EdgeCrypto.verify(previous.getPublic(), command, keys.sign(command))).as("jamais l'ancienne").isFalse();
        assertThat(EdgeEnvelope.sign(keys, command).kid()).isEqualTo(keys.kid());
    }

    @Test
    @DisplayName("fuite de l'ancienne clé (§3.1) : elle signe la liste {nouvelle} sans y figurer, même listée en previous-public-keys")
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
    @DisplayName("révoquée : la clé fuitée égale à la courante coupe le mode agent ; absente ou illisible, rien de plus n'est listé")
    void aRevokedEndorsingKeyNeverRelistsTheLeakedKey() {
        KeyPair current = EdgeTestKeys.p256();
        EdgeKeys same = EdgeKeys.load(EdgeTestKeys.pem(current.getPrivate()), List.of(), EdgeTestKeys.pem(current.getPrivate()), true);
        assertThat(same.active()).isFalse();
        assertThat(same.refusal()).hasValueSatisfying(r -> assertThat(r).contains("revoked"));

        for (String missing : new String[]{null, "", "<no value>", "pas une clé"}) {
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
    @DisplayName("clé d'endossement illisible ou égale à la courante : la courante signe la liste, le mode agent reste actif")
    void aBadEndorsingKeyFallsBack() {
        KeyPair current = EdgeTestKeys.p256();
        EdgeKeys unreadable = EdgeKeys.load(EdgeTestKeys.pem(current.getPrivate()), List.of(), "pas une clé");
        assertThat(unreadable.active()).isTrue();
        assertThat(unreadable.listSignerKid()).isEqualTo(unreadable.kid());
        EdgeKeys same = EdgeKeys.load(EdgeTestKeys.pem(current.getPrivate()), List.of(), EdgeTestKeys.pem(current.getPrivate()));
        assertThat(same.listSignerKid()).isEqualTo(same.kid());
        assertThat(same.listing()).hasSize(1);
    }

    @Test
    @DisplayName("GET /edge/keys : l'enveloppe et le champ keys en clair ; même réponse pendant 1 min, re-signée après")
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
     * Le vecteur {@code keys-vector.json} : produit par CE backend (rotation : l'ancienne clé endosse), relu ici
     * à chaque build, et vérifié côté agent par {@code verify_key_list}. Le régénérer :
     * {@code ./mvnw -pl app test -Dtest=EdgeKeysListTest -Dedge.keys.vector.write=true} (depuis backend/).
     */
    @Test
    @DisplayName("vecteur de test partagé avec l'agent : enveloppe ouverte par la clé d'ancrage, kind keys, kid ↔ clé")
    void theSharedVectorVerifies() throws Exception {
        if (Boolean.getBoolean("edge.keys.vector.write")) {
            KeyPair previous = EdgeTestKeys.p256();
            KeyPair current = EdgeTestKeys.p256();
            EdgeKeys keys = EdgeKeys.load(EdgeTestKeys.pem(current.getPrivate()), List.of(), EdgeTestKeys.pem(previous.getPrivate()));
            EdgeHandler handler = new EdgeHandler(null, keys, EdgeSettings.defaults(), null, null, () -> AT);
            Map<String, Object> vector = new LinkedHashMap<>();
            vector.put("description", "GET /api/v1/edge/keys rendu par graal-api (EdgeKeysListTest) : rotation, la clé d'ancrage "
                    + "(ancienne) endosse la liste {nouvelle, ancienne}. Clés de TEST, sans valeur.");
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
