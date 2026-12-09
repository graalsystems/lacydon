// SPDX-License-Identifier: Apache-2.0
package graal.systems.iam.keycloak.realmsync;

import com.sun.net.httpserver.HttpServer;
import graal.systems.jdbc.cluster.LeaderElection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.mockito.Mockito;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Dette 1 de {@code deploy/CLAUDE.md} (2026-10-06) : le tour de réconciliation contre un Keycloak
 * SIMULÉ (serveur HTTP du JDK) — les vrais chemins de l'API d'administration, le jeton porté, le
 * document entier renvoyé ; et rien hors du leader.
 */
class KeycloakRealmSyncTest {

    private HttpServer keycloak;
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final Map<String, String> bodies = new ConcurrentHashMap<>();

    @BeforeEach
    void start() throws Exception {
        this.keycloak = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.keycloak.createContext("/", exchange -> {
            String call = exchange.getRequestMethod() + " " + exchange.getRequestURI();
            this.calls.add(call + " " + exchange.getRequestHeaders().getFirst("Authorization"));
            this.bodies.put(call, new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String path = exchange.getRequestURI().getPath();
            String body;
            int status = 200;
            if ("GET".equals(exchange.getRequestMethod()) && path.equals("/admin/realms/admin")) {
                body = "{\"realm\":\"admin\",\"displayName\":\"graal — administration\",\"champInconnuDuServeur\":42}";
            } else if ("GET".equals(exchange.getRequestMethod()) && path.equals("/admin/realms/admin/clients")) {
                body = "[{\"id\":\"u-1\",\"clientId\":\"graal-ui\",\"publicClient\":true,\"redirectUris\":[\"https://app.ancien.test/*\"],\"secret\":\"jamais-lu\"}]";
            } else if ("GET".equals(exchange.getRequestMethod()) && path.startsWith("/admin/realms/admin/roles/")) {
                status = 404;
                body = "{}";
            } else {
                status = "POST".equals(exchange.getRequestMethod()) ? 201 : 204;
                body = "";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                exchange.getResponseBody().write(bytes);
            }
            exchange.close();
        });
        this.keycloak.start();
    }

    @AfterEach
    void stop() {
        this.keycloak.stop(0);
    }

    @SuppressWarnings("unchecked")
    private KeycloakRealmSync sync(Path file, boolean leader) {
        ObjectProvider<LeaderElection> election = Mockito.mock(ObjectProvider.class);
        LeaderElection fixed = new LeaderElection() {
            @Override
            public boolean isLeader() {
                return leader;
            }

            @Override
            public reactor.core.publisher.Flux<Boolean> leadership() {
                return reactor.core.publisher.Flux.just(leader);
            }
        };
        Mockito.when(election.getIfAvailable(Mockito.any())).thenReturn(fixed);
        return new KeycloakRealmSync(Mockito.mock(ObjectProvider.class), election, file.toString(), Duration.ofMinutes(2), base());
    }

    private String base() {
        return "http://127.0.0.1:" + this.keycloak.getAddress().getPort() + "/";
    }

    private RealmAdmin admin() {
        return new HttpRealmAdmin(base(), () -> "jeton-admin", JsonMapper.builder().build());
    }

    @Test
    @DisplayName("leader : le client relu par son clientId, renvoyé ENTIER (champs inconnus compris) avec la nouvelle URI, jeton porté ; rôle absent créé")
    void theLeaderReconcilesThroughTheAdminApi(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("realm-export.admin.json");
        Files.writeString(file, "{\"realm\":\"admin\",\"displayName\":\"graal — administration\","
                + "\"roles\":{\"realm\":[{\"name\":\"platform-admin\"}]},"
                + "\"clients\":[{\"clientId\":\"graal-ui\",\"publicClient\":true,\"redirectUris\":[\"https://app.nouveau.test/*\"]}]}");

        List<String> changes = sync(file, true).syncOnce(admin());

        assertThat(changes).containsExactly("rôle platform-admin : créé", "client graal-ui : redirectUris");
        assertThat(this.calls).allSatisfy(c -> assertThat(c).endsWith("Bearer jeton-admin"));
        assertThat(this.calls).anySatisfy(c -> assertThat(c).startsWith("GET /admin/realms/admin/clients?clientId=graal-ui"));
        assertThat(this.calls).noneSatisfy(c -> assertThat(c).startsWith("PUT /admin/realms/admin "));
        String put = this.bodies.get("PUT /admin/realms/admin/clients/u-1");
        assertThat(put).contains("https://app.nouveau.test/*").doesNotContain("app.ancien.test").contains("\"secret\":\"jamais-lu\"");
        assertThat(this.bodies.get("POST /admin/realms/admin/roles")).contains("platform-admin");
    }

    @Test
    @DisplayName("hors du leader : aucun appel à Keycloak ; export absent : rien, sans erreur")
    void followersAndMissingFilesDoNothing(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("realm-export.admin.json");
        Files.writeString(file, "{\"realm\":\"admin\"}");
        assertThat(sync(file, false).syncOnce(admin())).isEmpty();
        assertThat(sync(dir.resolve("absent.json"), true).syncOnce(admin())).isEmpty();
        assertThat(this.calls).isEmpty();
    }
}
