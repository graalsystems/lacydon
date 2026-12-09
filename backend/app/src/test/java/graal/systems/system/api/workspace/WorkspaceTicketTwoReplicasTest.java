package graal.systems.system.api.workspace;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.WorkspaceKeys;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.storage.job.jdbc.R2dbcSingleUseRepositoryAdapterImpl;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;
import reactor.netty.DisposableServer;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.server.HttpServer;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le ticket d'ouverture d'un espace (ADR 0028) est à usage unique À PLUSIEURS RÉPLIQUES (2026-10-03).
 * Deux {@link WorkspaceProxyFilter}, chacun avec son adaptateur, sur la MÊME base : avant, chaque
 * réplique tenait sa propre {@code ConcurrentHashMap}, et le ticket s'échangeait une fois par réplique.
 */
class WorkspaceTicketTwoReplicasTest {

    private static final Instant NOW = Instant.parse("2026-10-03T10:00:00Z");
    private static final String DOMAIN = "ws.test";
    private static final WorkspaceKeys KEYS = new WorkspaceKeys("cle-de-test-des-espaces");

    private static ReplicaTestDatabase db;
    private static DisposableServer a;
    private static DisposableServer b;

    @BeforeAll
    static void replicas() throws Exception {
        db = ReplicaTestDatabase.create("cluster_ticket");
        db.migrate("s_system", "classpath:/db/changelog/db.changelog-job-master.xml");
        a = replica();
        b = replica();
    }

    @AfterAll
    static void stop() {
        a.disposeNow();
        b.disposeNow();
    }

    private static DisposableServer replica() {
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        // L'outil derrière l'espace n'est pas joignable : l'échange du ticket n'en a pas besoin (jupyter).
        WorkspaceProxyFilter filter = new WorkspaceProxyFilter(KEYS, null, null, namespaces, "http://127.0.0.1:1", DOMAIN,
                new R2dbcSingleUseRepositoryAdapterImpl(db.newDatabaseClient()), Clock.fixed(NOW, ZoneOffset.UTC));
        var handler = WebHttpHandlerBuilder.webHandler(exchange -> {
                    exchange.getResponse().setStatusCode(HttpStatus.I_AM_A_TEAPOT);
                    return exchange.getResponse().setComplete();
                })
                .filter(filter)
                .build();
        return HttpServer.create().port(0).handle(new ReactorHttpHandlerAdapter(handler)).bindNow();
    }

    private static String ticket(String nonce) {
        return KEYS.sign(WorkspaceKeys.Purpose.TICKET,
                new WorkspaceKeys.Session("energie-demo", "ws-r", "jupyter", "claire", NOW.plusSeconds(60).getEpochSecond(), nonce));
    }

    private static int open(DisposableServer replica, String ticket) {
        return HttpClient.create().followRedirect(false)
                .headers(h -> h.set("Host", "ws-r." + DOMAIN))
                .get().uri("http://127.0.0.1:" + replica.port() + "/_graal/open?ticket=" + ticket)
                .response().map(r -> r.status().code())
                .block(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("un ticket échangé sur A est refusé sur B (et sur A)")
    void aTicketOpensOnlyOnce() {
        String t = ticket("n-" + UUID.randomUUID());
        assertThat(open(a, t)).as("A ouvre la session").isEqualTo(303);
        assertThat(open(b, t)).as("B refuse le même ticket").isEqualTo(401);
        assertThat(open(a, t)).as("A aussi").isEqualTo(401);
    }

    @Test
    @DisplayName("le même ticket présenté au même instant aux deux répliques : une seule session")
    void concurrentPresentationsOpenOneSession() {
        String t = ticket("n-" + UUID.randomUUID());
        List<Integer> statuses = Flux.range(0, 8)
                .flatMap(i -> reactor.core.publisher.Mono.fromCallable(() -> open(i % 2 == 0 ? a : b, t)).subscribeOn(Schedulers.boundedElastic()))
                .collectList()
                .block(Duration.ofSeconds(30));
        assertThat(statuses).hasSize(8);
        assertThat(statuses.stream().filter(s -> s == 303).count()).as("une session, une seule").isEqualTo(1);
    }
}
