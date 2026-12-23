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
 * Protocol v1 §5: the broker token and authorization PER TOPIC. Two devices of two tenants; everything that
 * is not "read ITS commands, publish ITS events, on amq.topic" is refused.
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
        // The nonces like s_system.edge_broker_nonce (EdgeStoreOnPostgresTest#brokerNonces proves it on PostgreSQL):
        // first presentation, then at most maxUses within the window.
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

    /** A fresh token (nonce never seen) on each call, like the agent on each connection. */
    private String token(KeyPair key, String tenant, String device, long exp) {
        return EdgeBrokerAuth.token(key.getPrivate(), tenant, device, exp, "test-nonce-" + String.format("%010d", ++this.nonce));
    }

    private static Map<String, String> login(String username, String password) {
        return Map.of("username", username, "password", password, "client_id", "graal-" + username);
    }

    private boolean decide(String path, Map<String, String> form) {
        return Boolean.TRUE.equals(this.auth.decide(path, form).block());
    }

    @Test
    @DisplayName("user: the device token, signed by ITS key, within 5 min, client_id graal-<d> → allow")
    void aValidTokenIsAllowed() {
        String token = token(this.k1, T1, D1, NOW.getEpochSecond() + 240);
        assertThat(decide("user", login(D1, token))).isTrue();
    }

    @Test
    @DisplayName("user: client_id absent (AMQP connection) or from another device (session theft) → deny")
    void clientIdIsRequired() {
        long exp = NOW.getEpochSecond() + 240;
        assertThat(decide("user", Map.of("username", D1, "password", token(this.k1, T1, D1, exp)))).as("without client_id").isFalse();
        assertThat(decide("user", Map.of("username", D1, "password", token(this.k1, T1, D1, exp), "client_id", "graal-" + D2)))
                .as("client_id of another device").isFalse();
        assertThat(decide("user", Map.of("username", D1, "password", token(this.k1, T1, D1, exp), "client_id", D1)))
                .as("client_id without the prefix").isFalse();
    }

    @Test
    @DisplayName("user: TTL max 5 min (+ 60 s); BOTH calls of a CONNECT pass, a replay (3rd presentation, or after 30 s) does not")
    void shortLivedSingleUseTokens() {
        assertThat(decide("user", login(D1, token(this.k1, T1, D1, NOW.getEpochSecond() + 600)))).as("10 min: too long").isFalse();
        assertThat(decide("user", login(D1, token(this.k1, T1, D1, NOW.getEpochSecond() + 360)))).as("5 min + drift: accepted").isTrue();
        String once = token(this.k1, T1, D1, NOW.getEpochSecond() + 240);
        assertThat(decide("user", login(D1, once))).as("CONNECT: authentication").isTrue();
        assertThat(decide("user", login(D1, once))).as("CONNECT: authorization (same token, same second)").isTrue();
        assertThat(decide("user", login(D1, once))).as("third presentation: replay").isFalse();
        String later = token(this.k1, T1, D1, NOW.getEpochSecond() + 240);
        assertThat(decide("user", login(D1, later))).isTrue();
        this.clock.set(NOW.plusSeconds(31));
        assertThat(decide("user", login(D1, later))).as("the same token 31 s later").isFalse();
        this.clock.set(NOW);
        Mockito.verify(this.store, Mockito.atLeastOnce()).claimBrokerNonce(ArgumentMatchers.eq(D1), ArgumentMatchers.startsWith("test-nonce-"),
                ArgumentMatchers.eq(NOW), ArgumentMatchers.eq(NOW.minusSeconds(30)), ArgumentMatchers.eq(2),
                ArgumentMatchers.eq(Instant.ofEpochSecond(NOW.getEpochSecond() + 240 + 60)));
        String forged = token(this.k2, T1, D1, NOW.getEpochSecond() + 240);
        Mockito.clearInvocations(this.store);
        assertThat(decide("user", login(D1, forged))).isFalse();
        Mockito.verify(this.store, Mockito.never()).claimBrokerNonce(ArgumentMatchers.anyString(), ArgumentMatchers.anyString(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.anyInt(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("user: token of another device, signed by another key, of another tenant, expired or too long → deny")
    void badTokensAreDenied() {
        long exp = NOW.getEpochSecond() + 240;
        assertThat(decide("user", login(D2, token(this.k1, T1, D1, exp)))).as("name ≠ device of the token").isFalse();
        assertThat(decide("user", login(D1, token(this.k2, T1, D1, exp)))).as("signed by someone else's key").isFalse();
        assertThat(decide("user", login(D1, token(this.k1, T2, D1, exp)))).as("another tenant").isFalse();
        assertThat(decide("user", login(D1, token(this.k1, T1, D1, NOW.getEpochSecond() - 1)))).as("expired").isFalse();
        assertThat(decide("user", login(D1, token(this.k1, T1, D1, NOW.getEpochSecond() + 7200)))).as("more than an hour").isFalse();
        assertThat(decide("user", login(D1, "GRAAL-EDGE-V1.x"))).as("unreadable").isFalse();
        assertThat(decide("user", Map.of("username", D1, "client_id", "graal-" + D1))).as("without a password").isFalse();
        String unknown = "33333333-3333-4333-8333-333333333333";
        assertThat(decide("user", login(unknown, token(this.k1, T1, unknown, exp)))).as("device unknown").isFalse();
    }

    @Test
    @DisplayName("topic: read on ITS commands, write on ITS events → allow")
    void ownTopicsAreAllowed() {
        assertThat(decide("topic", topic(D1, "read", "graal.v1." + T1 + "." + D1 + ".cmd"))).isTrue();
        assertThat(decide("topic", topic(D1, "write", "graal.v1." + T1 + "." + D1 + ".evt"))).isTrue();
    }

    @Test
    @DisplayName("topic: other device, other tenant, wildcard, reversed direction, other exchange → deny")
    void foreignTopicsAreDenied() {
        assertThat(decide("topic", topic(D1, "read", "graal.v1." + T2 + "." + D2 + ".cmd"))).as("commands of another device").isFalse();
        assertThat(decide("topic", topic(D1, "write", "graal.v1." + T2 + "." + D1 + ".evt"))).as("claiming to be from another tenant").isFalse();
        assertThat(decide("topic", topic(D1, "read", "graal.v1." + T1 + ".#"))).as("joker #").isFalse();
        assertThat(decide("topic", topic(D1, "read", "graal.v1." + T1 + ".*.cmd"))).as("joker *").isFalse();
        assertThat(decide("topic", topic(D1, "write", "graal.v1." + T1 + "." + D1 + ".cmd"))).as("publishing commands").isFalse();
        assertThat(decide("topic", topic(D1, "read", "graal.v1." + T1 + "." + D1 + ".evt"))).as("reading events").isFalse();
        Map<String, String> otherExchange = new java.util.HashMap<>(topic(D1, "read", "graal.v1." + T1 + "." + D1 + ".cmd"));
        otherExchange.put("name", "amq.fanout");
        assertThat(decide("topic", otherExchange)).as("other exchange").isFalse();
        Map<String, String> otherClient = new java.util.HashMap<>(topic(D1, "read", "graal.v1." + T1 + "." + D1 + ".cmd"));
        otherClient.put("variable_map.client_id", "graal-" + D2);
        assertThat(decide("topic", otherClient)).as("another one's client_id").isFalse();
        Map<String, String> noClient = new java.util.HashMap<>(topic(D1, "read", "graal.v1." + T1 + "." + D1 + ".cmd"));
        noClient.remove("variable_map.client_id");
        assertThat(decide("topic", noClient)).as("variable_map.client_id absent: deny by default").isFalse();
    }

    @Test
    @DisplayName("resource: amq.topic read/write and ITS session queues; neither configure on the exchange nor another's queue")
    void resources() {
        assertThat(decide("resource", resource(D1, "exchange", "amq.topic", "write"))).isTrue();
        assertThat(decide("resource", resource(D1, "exchange", "amq.topic", "read"))).isTrue();
        for (String permission : java.util.List.of("configure", "read", "write")) {
            assertThat(decide("resource", resource(D1, "queue", "mqtt-subscription-graal-" + D1 + "qos1", permission))).as(permission).isTrue();
            assertThat(decide("resource", resource(D1, "queue", "mqtt-will-graal-" + D1, permission))).as("will " + permission).isTrue();
        }
        assertThat(decide("resource", resource(D1, "queue", "mqtt-subscription-graal-" + D1 + "qos0", "read"))).as("QoS 0: not requested").isFalse();
        Map<String, String> otherClient = new java.util.HashMap<>(resource(D1, "queue", "mqtt-subscription-graal-" + D1 + "qos1", "read"));
        otherClient.put("client_id", "graal-" + D2);
        assertThat(decide("resource", otherClient)).as("another one's client_id").isFalse();
        Map<String, String> noClient = new java.util.HashMap<>(resource(D1, "exchange", "amq.topic", "write"));
        noClient.remove("client_id");
        assertThat(decide("resource", noClient)).as("without client_id").isFalse();
        assertThat(decide("resource", resource(D1, "exchange", "amq.topic", "configure"))).as("declaring the exchange").isFalse();
        assertThat(decide("resource", resource(D1, "exchange", "amq.direct", "write"))).as("other exchange").isFalse();
        assertThat(decide("resource", resource(D1, "queue", "mqtt-subscription-graal-" + D2 + "qos1", "read"))).as("another one's queue").isFalse();
        assertThat(decide("resource", resource(D1, "queue", "graal.edge.events", "read"))).as("the platform's queue").isFalse();
    }

    @Test
    @DisplayName("vhost: the configured vhost only, for a known device")
    void vhosts() {
        assertThat(decide("vhost", Map.of("username", D1, "vhost", "/", "client_id", "graal-" + D1))).isTrue();
        assertThat(decide("vhost", Map.of("username", D1, "vhost", "other", "client_id", "graal-" + D1))).isFalse();
        assertThat(decide("vhost", Map.of("username", "unknown", "vhost", "/", "client_id", "graal-unknown"))).isFalse();
        assertThat(decide("vhost", Map.of("username", D1, "vhost", "/"))).as("without client_id").isFalse();
        assertThat(decide("vhost", Map.of("username", D1, "vhost", "/", "client_id", "graal-" + D2))).as("another one's client_id").isFalse();
        assertThat(decide("unknown", Map.of("username", D1))).as("unknown path").isFalse();
    }

    private static Map<String, String> topic(String user, String permission, String routingKey) {
        return Map.of("username", user, "vhost", "/", "resource", "topic", "name", "amq.topic",
                "permission", permission, "routing_key", routingKey, "variable_map.client_id", "graal-" + user);
    }

    private static Map<String, String> resource(String user, String resource, String name, String permission) {
        return Map.of("username", user, "vhost", "/", "resource", resource, "name", name, "permission", permission, "client_id", "graal-" + user);
    }
}
