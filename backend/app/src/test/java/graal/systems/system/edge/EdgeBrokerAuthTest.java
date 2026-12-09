package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Device;
import graal.systems.system.adapter.DeviceRepositoryAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.security.KeyPair;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Protocole v1 §5 : le jeton broker et l'autorisation PAR SUJET. Deux devices de deux locataires ; tout ce
 * qui n'est pas « lire SES commandes, publier SES événements, sur amq.topic » est refusé.
 */
class EdgeBrokerAuthTest {

    static final Instant NOW = Instant.parse("2026-10-19T10:00:00Z");
    static final String T1 = "tenant-a";
    static final String T2 = "tenant-b";
    static final String D1 = "11111111-1111-4111-8111-111111111111";
    static final String D2 = "22222222-2222-4222-8222-222222222222";

    final KeyPair k1 = EdgeTestKeys.p256();
    final KeyPair k2 = EdgeTestKeys.p256();
    EdgeBrokerAuth auth;

    @BeforeEach
    void setUp() {
        EdgeStore store = Mockito.mock(EdgeStore.class);
        Mockito.when(store.deviceTenant(D1)).thenReturn(Mono.just(T1));
        Mockito.when(store.deviceTenant(D2)).thenReturn(Mono.just(T2));
        Mockito.when(store.deviceTenant(ArgumentMatchers.argThat(id -> !D1.equals(id) && !D2.equals(id)))).thenReturn(Mono.empty());
        DeviceRepositoryAdapter devices = Mockito.mock(DeviceRepositoryAdapter.class);
        Mockito.when(devices.findDeviceById(ArgumentMatchers.any(Tenant.class), ArgumentMatchers.anyString())).thenAnswer(call -> {
            Tenant tenant = call.getArgument(0);
            String id = call.getArgument(1);
            Device device = T1.equals(tenant.getId()) && D1.equals(id) ? EdgeTestKeys.agentDevice(D1, this.k1)
                    : T2.equals(tenant.getId()) && D2.equals(id) ? EdgeTestKeys.agentDevice(D2, this.k2) : null;
            return Mono.justOrEmpty(device);
        });
        // Les nonces comme s_system.edge_broker_nonce (EdgeStoreOnPostgresTest#brokerNonces le prouve sur PostgreSQL) :
        // première présentation, puis au plus maxUses dans la fenêtre.
        Map<String, Instant> first = new java.util.concurrent.ConcurrentHashMap<>();
        Map<String, Integer> uses = new java.util.concurrent.ConcurrentHashMap<>();
        Mockito.when(store.claimBrokerNonce(ArgumentMatchers.anyString(), ArgumentMatchers.anyString(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.anyInt(), ArgumentMatchers.any())).thenAnswer(call -> {
            String key = call.getArgument(0) + ":" + call.getArgument(1);
            Instant now = call.getArgument(2);
            Instant windowStart = call.getArgument(3);
            int max = call.getArgument(4);
            if (!first.containsKey(key)) {
                first.put(key, now);
                uses.put(key, 1);
                return Mono.just(true);
            }
            if (!first.get(key).isBefore(windowStart) && uses.get(key) < max) {
                uses.merge(key, 1, Integer::sum);
                return Mono.just(true);
            }
            return Mono.just(false);
        });
        this.store = store;
        this.clock = new java.util.concurrent.atomic.AtomicReference<>(NOW);
        this.auth = new EdgeBrokerAuth(store, devices, EdgeSettings.defaults(), () -> this.clock.get());
    }

    EdgeStore store;
    java.util.concurrent.atomic.AtomicReference<Instant> clock;
    int nonce;

    /** Un jeton neuf (nonce jamais vu) à chaque appel, comme l'agent à chaque connexion. */
    private String token(KeyPair key, String tenant, String device, long exp) {
        return EdgeBrokerAuth.token(key.getPrivate(), tenant, device, exp, "nonce-de-test-" + String.format("%010d", ++this.nonce));
    }

    private static Map<String, String> login(String username, String password) {
        return Map.of("username", username, "password", password, "client_id", "graal-" + username);
    }

    private boolean decide(String path, Map<String, String> form) {
        return Boolean.TRUE.equals(this.auth.decide(path, form).block());
    }

    @Test
    @DisplayName("user : le jeton du device, signé par SA clé, dans les 5 min, client_id graal-<d> → allow")
    void aValidTokenIsAllowed() {
        String token = token(this.k1, T1, D1, NOW.getEpochSecond() + 240);
        assertThat(decide("user", login(D1, token))).isTrue();
    }

    @Test
    @DisplayName("user : client_id absent (connexion AMQP) ou d'un autre device (vol de session) → deny")
    void clientIdIsRequired() {
        long exp = NOW.getEpochSecond() + 240;
        assertThat(decide("user", Map.of("username", D1, "password", token(this.k1, T1, D1, exp)))).as("sans client_id").isFalse();
        assertThat(decide("user", Map.of("username", D1, "password", token(this.k1, T1, D1, exp), "client_id", "graal-" + D2)))
                .as("client_id d'un autre device").isFalse();
        assertThat(decide("user", Map.of("username", D1, "password", token(this.k1, T1, D1, exp), "client_id", D1)))
                .as("client_id sans le préfixe").isFalse();
    }

    @Test
    @DisplayName("user : TTL max 5 min (+ 60 s) ; les DEUX appels d'un CONNECT passent, un rejeu (3e présentation, ou après 30 s) non")
    void shortLivedSingleUseTokens() {
        assertThat(decide("user", login(D1, token(this.k1, T1, D1, NOW.getEpochSecond() + 600)))).as("10 min : trop long").isFalse();
        assertThat(decide("user", login(D1, token(this.k1, T1, D1, NOW.getEpochSecond() + 360)))).as("5 min + dérive : accepté").isTrue();
        String once = token(this.k1, T1, D1, NOW.getEpochSecond() + 240);
        assertThat(decide("user", login(D1, once))).as("CONNECT : authentification").isTrue();
        assertThat(decide("user", login(D1, once))).as("CONNECT : autorisation (même jeton, même seconde)").isTrue();
        assertThat(decide("user", login(D1, once))).as("troisième présentation : rejeu").isFalse();
        String later = token(this.k1, T1, D1, NOW.getEpochSecond() + 240);
        assertThat(decide("user", login(D1, later))).isTrue();
        this.clock.set(NOW.plusSeconds(31));
        assertThat(decide("user", login(D1, later))).as("le même jeton 31 s plus tard").isFalse();
        this.clock.set(NOW);
        Mockito.verify(this.store, Mockito.atLeastOnce()).claimBrokerNonce(ArgumentMatchers.eq(D1), ArgumentMatchers.startsWith("nonce-de-test-"),
                ArgumentMatchers.eq(NOW), ArgumentMatchers.eq(NOW.minusSeconds(30)), ArgumentMatchers.eq(2),
                ArgumentMatchers.eq(Instant.ofEpochSecond(NOW.getEpochSecond() + 240 + 60)));
        String forged = token(this.k2, T1, D1, NOW.getEpochSecond() + 240);
        Mockito.clearInvocations(this.store);
        assertThat(decide("user", login(D1, forged))).isFalse();
        Mockito.verify(this.store, Mockito.never()).claimBrokerNonce(ArgumentMatchers.anyString(), ArgumentMatchers.anyString(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.anyInt(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("user : jeton d'un autre device, signé par une autre clé, d'un autre locataire, expiré ou trop long → deny")
    void badTokensAreDenied() {
        long exp = NOW.getEpochSecond() + 240;
        assertThat(decide("user", login(D2, token(this.k1, T1, D1, exp)))).as("nom ≠ device du jeton").isFalse();
        assertThat(decide("user", login(D1, token(this.k2, T1, D1, exp)))).as("signé par la clé d'un autre").isFalse();
        assertThat(decide("user", login(D1, token(this.k1, T2, D1, exp)))).as("autre locataire").isFalse();
        assertThat(decide("user", login(D1, token(this.k1, T1, D1, NOW.getEpochSecond() - 1)))).as("expiré").isFalse();
        assertThat(decide("user", login(D1, token(this.k1, T1, D1, NOW.getEpochSecond() + 7200)))).as("plus d'une heure").isFalse();
        assertThat(decide("user", login(D1, "GRAAL-EDGE-V1.x"))).as("illisible").isFalse();
        assertThat(decide("user", Map.of("username", D1, "client_id", "graal-" + D1))).as("sans mot de passe").isFalse();
        String unknown = "33333333-3333-4333-8333-333333333333";
        assertThat(decide("user", login(unknown, token(this.k1, T1, unknown, exp)))).as("device inconnu").isFalse();
    }

    @Test
    @DisplayName("topic : read sur SES commandes, write sur SES événements → allow")
    void ownTopicsAreAllowed() {
        assertThat(decide("topic", topic(D1, "read", "graal.v1." + T1 + "." + D1 + ".cmd"))).isTrue();
        assertThat(decide("topic", topic(D1, "write", "graal.v1." + T1 + "." + D1 + ".evt"))).isTrue();
    }

    @Test
    @DisplayName("topic : autre device, autre locataire, joker, sens inversé, autre échange → deny")
    void foreignTopicsAreDenied() {
        assertThat(decide("topic", topic(D1, "read", "graal.v1." + T2 + "." + D2 + ".cmd"))).as("commandes d'un autre device").isFalse();
        assertThat(decide("topic", topic(D1, "write", "graal.v1." + T2 + "." + D1 + ".evt"))).as("se dire d'un autre locataire").isFalse();
        assertThat(decide("topic", topic(D1, "read", "graal.v1." + T1 + ".#"))).as("joker #").isFalse();
        assertThat(decide("topic", topic(D1, "read", "graal.v1." + T1 + ".*.cmd"))).as("joker *").isFalse();
        assertThat(decide("topic", topic(D1, "write", "graal.v1." + T1 + "." + D1 + ".cmd"))).as("publier des commandes").isFalse();
        assertThat(decide("topic", topic(D1, "read", "graal.v1." + T1 + "." + D1 + ".evt"))).as("lire les événements").isFalse();
        Map<String, String> otherExchange = new java.util.HashMap<>(topic(D1, "read", "graal.v1." + T1 + "." + D1 + ".cmd"));
        otherExchange.put("name", "amq.fanout");
        assertThat(decide("topic", otherExchange)).as("autre échange").isFalse();
        Map<String, String> otherClient = new java.util.HashMap<>(topic(D1, "read", "graal.v1." + T1 + "." + D1 + ".cmd"));
        otherClient.put("variable_map.client_id", "graal-" + D2);
        assertThat(decide("topic", otherClient)).as("client_id d'un autre").isFalse();
        Map<String, String> noClient = new java.util.HashMap<>(topic(D1, "read", "graal.v1." + T1 + "." + D1 + ".cmd"));
        noClient.remove("variable_map.client_id");
        assertThat(decide("topic", noClient)).as("variable_map.client_id absent : refus par défaut").isFalse();
    }

    @Test
    @DisplayName("resource : amq.topic en lecture/écriture et SES files de session ; ni configure de l'échange, ni la file d'un autre")
    void resources() {
        assertThat(decide("resource", resource(D1, "exchange", "amq.topic", "write"))).isTrue();
        assertThat(decide("resource", resource(D1, "exchange", "amq.topic", "read"))).isTrue();
        for (String permission : java.util.List.of("configure", "read", "write")) {
            assertThat(decide("resource", resource(D1, "queue", "mqtt-subscription-graal-" + D1 + "qos1", permission))).as(permission).isTrue();
            assertThat(decide("resource", resource(D1, "queue", "mqtt-will-graal-" + D1, permission))).as("will " + permission).isTrue();
        }
        assertThat(decide("resource", resource(D1, "queue", "mqtt-subscription-graal-" + D1 + "qos0", "read"))).as("QoS 0 : non demandée").isFalse();
        Map<String, String> otherClient = new java.util.HashMap<>(resource(D1, "queue", "mqtt-subscription-graal-" + D1 + "qos1", "read"));
        otherClient.put("client_id", "graal-" + D2);
        assertThat(decide("resource", otherClient)).as("client_id d'un autre").isFalse();
        Map<String, String> noClient = new java.util.HashMap<>(resource(D1, "exchange", "amq.topic", "write"));
        noClient.remove("client_id");
        assertThat(decide("resource", noClient)).as("sans client_id").isFalse();
        assertThat(decide("resource", resource(D1, "exchange", "amq.topic", "configure"))).as("déclarer l'échange").isFalse();
        assertThat(decide("resource", resource(D1, "exchange", "amq.direct", "write"))).as("autre échange").isFalse();
        assertThat(decide("resource", resource(D1, "queue", "mqtt-subscription-graal-" + D2 + "qos1", "read"))).as("file d'un autre").isFalse();
        assertThat(decide("resource", resource(D1, "queue", "graal.edge.events", "read"))).as("la file de la plateforme").isFalse();
    }

    @Test
    @DisplayName("vhost : le vhost configuré seulement, pour un device connu")
    void vhosts() {
        assertThat(decide("vhost", Map.of("username", D1, "vhost", "/", "client_id", "graal-" + D1))).isTrue();
        assertThat(decide("vhost", Map.of("username", D1, "vhost", "autre", "client_id", "graal-" + D1))).isFalse();
        assertThat(decide("vhost", Map.of("username", "inconnu", "vhost", "/", "client_id", "graal-inconnu"))).isFalse();
        assertThat(decide("vhost", Map.of("username", D1, "vhost", "/"))).as("sans client_id").isFalse();
        assertThat(decide("vhost", Map.of("username", D1, "vhost", "/", "client_id", "graal-" + D2))).as("client_id d'un autre").isFalse();
        assertThat(decide("inconnu", Map.of("username", D1))).as("chemin inconnu").isFalse();
    }

    private static Map<String, String> topic(String user, String permission, String routingKey) {
        return Map.of("username", user, "vhost", "/", "resource", "topic", "name", "amq.topic",
                "permission", permission, "routing_key", routingKey, "variable_map.client_id", "graal-" + user);
    }

    private static Map<String, String> resource(String user, String resource, String name, String permission) {
        return Map.of("username", user, "vhost", "/", "resource", resource, "name", name, "permission", permission, "client_id", "graal-" + user);
    }
}
