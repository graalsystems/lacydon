package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Le DRAINAGE d'un membre avant une descente d'échelle (ADR 0120 §3, lot 9), contre un faux moteur en HTTPS épinglé
 * ({@link FakeEngineServer}) : l'ordre des gestes propres à chaque moteur, le compte qui les porte, l'attente bornée.
 * Ce que les VRAIS moteurs en disent : OpenSearch mesuré sous Docker (2026-11-14) ; Qdrant et Neo4j Enterprise : non
 * mesurés, à prouver sur k3d ({@code DataStoreEnginesK3dLiveTest}).
 */
class DataStoreScaleDownTest {

    private static final String MEMBER = "ds-abc-2";
    private static final String ADMIN = String.join("", "Admin", "Factice", "42");

    private static String basic(String user, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("OpenSearch : exclusion d'allocation, attente du dernier shard, exclusion de vote ; puis levée des exclusions — compte admin")
    void openSearch() throws Exception {
        AtomicInteger polls = new AtomicInteger();
        try (FakeEngineServer server = new FakeEngineServer(r -> {
            if (r.path().startsWith("/_cat/allocation/")) {
                return new FakeEngineServer.Reply(200, polls.incrementAndGet() < 2 ? "[{\"shards\":\"2\",\"node\":\"" + MEMBER + "\"}]" : "[]");
            }
            if (r.path().startsWith("/_cluster/health")) {
                return new FakeEngineServer.Reply(200, "{\"relocating_shards\":0}");
            }
            return new FakeEngineServer.Reply(200, "{\"acknowledged\":true}");
        })) {
            OpenSearchEngine.drainBlocking(server.base(), ADMIN, server.pem(), MEMBER, Duration.ofSeconds(30));
            OpenSearchEngine.forgetBlocking(server.base(), ADMIN, server.pem());
            assertThat(server.lines()).first().isEqualTo(
                    "PUT /_cluster/settings {\"persistent\":{\"cluster.routing.allocation.exclude._name\":\"" + MEMBER + "\"}}");
            assertThat(server.lines()).filteredOn(l -> l.startsWith("GET /_cat/allocation/" + MEMBER)).hasSize(2);
            assertThat(server.lines()).containsSubsequence(
                    "POST /_cluster/voting_config_exclusions?node_names=" + MEMBER + "&timeout=30s",
                    "DELETE /_cluster/voting_config_exclusions?wait_for_removal=false",
                    "PUT /_cluster/settings {\"persistent\":{\"cluster.routing.allocation.exclude._name\":null}}");
            assertThat(server.requests).allSatisfy(r -> assertThat(r.authorization()).isEqualTo(basic("admin", ADMIN)));
        }
    }

    @Test
    @DisplayName("OpenSearch : un nœud qui garde ses shards au-delà de l'attente — 400 nommé, aucune exclusion de vote")
    void openSearchTimeout() throws Exception {
        try (FakeEngineServer server = new FakeEngineServer(r -> r.path().startsWith("/_cat/allocation/")
                ? new FakeEngineServer.Reply(200, "[{\"shards\":\"1\"}]")
                : new FakeEngineServer.Reply(200, "{\"relocating_shards\":0,\"acknowledged\":true}"))) {
            assertThatThrownBy(() -> OpenSearchEngine.drainBlocking(server.base(), ADMIN, server.pem(), MEMBER, Duration.ofMillis(10)))
                    .isInstanceOf(InternalException.class).hasMessageContaining("still holds shards");
            assertThat(server.lines()).noneMatch(l -> l.contains("voting_config_exclusions"));
        }
    }

    @Test
    @DisplayName("Qdrant : shard copié ailleurs → drop_replica, shard seul → move_shard vers le pair le moins chargé ; puis DELETE /cluster/peer — clé d'écriture")
    void qdrant() throws Exception {
        AtomicInteger round = new AtomicInteger();
        String peers = "{\"result\":{\"peers\":{"
                + "\"11\":{\"uri\":\"https://ds-abc-0.ds-abc-hl.ns.svc:6335/\"},"
                + "\"22\":{\"uri\":\"https://ds-abc-1.ds-abc-hl.ns.svc:6335/\"},"
                + "\"33\":{\"uri\":\"https://" + MEMBER + ".ds-abc-hl.ns.svc:6335/\"}}}}";
        try (FakeEngineServer server = new FakeEngineServer(r -> {
            if (r.path().equals("/cluster")) {
                return new FakeEngineServer.Reply(200, peers);
            }
            if (r.path().equals("/collections")) {
                return new FakeEngineServer.Reply(200, "{\"result\":{\"collections\":[{\"name\":\"docs\"}]}}");
            }
            if (r.method().equals("GET") && r.path().equals("/collections/docs/cluster")) {
                // Premier tour : shard 0 sur 11 et 33, shard 1 sur 33 seul, 22 vide. Ensuite : plus rien sur 33.
                return new FakeEngineServer.Reply(200, round.incrementAndGet() == 1
                        ? "{\"result\":{\"peer_id\":11,\"local_shards\":[{\"shard_id\":0}],\"remote_shards\":[{\"shard_id\":0,\"peer_id\":33},{\"shard_id\":1,\"peer_id\":33}],\"shard_transfers\":[]}}"
                        : "{\"result\":{\"peer_id\":11,\"local_shards\":[{\"shard_id\":0}],\"remote_shards\":[{\"shard_id\":1,\"peer_id\":22}],\"shard_transfers\":[]}}");
            }
            return new FakeEngineServer.Reply(200, "{\"result\":true}");
        })) {
            QdrantEngine.drainBlocking(server.base(), ADMIN, server.pem(), MEMBER, Duration.ofSeconds(30));
            QdrantEngine.forgetBlocking(server.base(), ADMIN, server.pem(), MEMBER);
            assertThat(server.lines()).contains(
                    "POST /collections/docs/cluster {\"drop_replica\":{\"shard_id\":0,\"peer_id\":33}}",
                    "POST /collections/docs/cluster {\"move_shard\":{\"shard_id\":1,\"from_peer_id\":33,\"to_peer_id\":22}}");
            assertThat(server.lines()).last().isEqualTo("DELETE /cluster/peer/33");
            assertThat(server.requests).allSatisfy(r -> assertThat(r.apiKey()).isEqualTo(ADMIN));
        }
    }

    @Test
    @DisplayName("Neo4j Enterprise : DEALLOCATE DATABASES FROM SERVER, attente de Deallocated, puis DROP SERVER — base system, compte neo4j")
    void neo4jEnterprise() throws Exception {
        AtomicInteger shows = new AtomicInteger();
        String id = "0b7a4c1e-2f3d-4e5a-9b6c-7d8e9f0a1b2c";
        try (FakeEngineServer server = new FakeEngineServer(r -> {
            if (r.body().contains("SHOW SERVERS")) {
                String state = shows.incrementAndGet() == 1 ? "Enabled" : "Deallocated";
                return new FakeEngineServer.Reply(200, "{\"data\":{\"fields\":[\"serverId\",\"address\",\"state\"],\"values\":["
                        + "[\"11111111-2222-4333-8444-555555555555\",\"ds-abc-0.ds-abc-hl.ns.svc:7687\",\"Enabled\"],"
                        + "[\"" + id + "\",\"" + MEMBER + ".ds-abc-hl.ns.svc:7687\",\"" + state + "\"]]}}");
            }
            return new FakeEngineServer.Reply(202, "{\"data\":{\"fields\":[],\"values\":[]}}");
        })) {
            Neo4jEngine.drainBlocking(server.base(), ADMIN, server.pem(), MEMBER, Duration.ofSeconds(30));
            Neo4jEngine.forgetBlocking(server.base(), ADMIN, server.pem(), MEMBER);
            assertThat(server.requests).allSatisfy(r -> {
                assertThat(r.path()).isEqualTo("/db/system/query/v2");
                assertThat(r.authorization()).isEqualTo(basic("neo4j", ADMIN));
            });
            assertThat(server.lines()).anyMatch(l -> l.contains("DEALLOCATE DATABASES FROM SERVER '" + id + "'"))
                    .anyMatch(l -> l.contains("DROP SERVER '" + id + "'"))
                    .noneMatch(l -> l.contains("11111111-2222-4333-8444-555555555555"));
        }
    }
}
