package graal.systems.app.workspace;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.context.FullContext;
import graal.systems.app.context.FullContextTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.net.URI;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A workspace session on the <strong>real</strong> context (ADR 0028): security chain,
 * RBAC in the database, {@code WorkspaceProxyFilter} filter. Opening a workspace requires
 * {@code /workspace/edit} on THIS workspace; a reader, another tenant or an anonymous caller get
 * no cookie, and without a cookie the workspace is not reached.
 */
class WorkspaceSessionContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String WS = "c13-ws-vscode";
    static final String WS_SAS = "c13-ws-sas-studio";

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql(
                "insert into s_system.workspace(id, tenant_id, created, name, description, owner, type, version, updated, infrastructure_id, instance_type, metadata) values "
                        + "('" + WS + "', '" + TENANT_A + "', now(), 'code', 'c13', 'c7-user-a', 'vscode', '1', now(), 'c13-infra', 'Standard_General_G4_v1', '{}'), "
                        + "('" + WS_SAS + "', '" + TENANT_A + "', now(), 'sas', 'c13', 'c7-user-a', 'sas-studio', '1', now(), 'c13-infra', 'Standard_General_G4_v1', '{}') "
                        + "on conflict do nothing",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('c13-owner', '" + TENANT_A + "', 'sub-c13-o', 'olga', '***************', 'olga@graal.test', false, now(), now()), "
                        + "('c13-reader', '" + TENANT_A + "', 'sub-c13-r', 'remi', '***************', 'remi@graal.test', false, now(), now()) "
                        + "on conflict do nothing",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('c13-ra-owner', '" + TENANT_A + "', '0000-0000-0000-0029', 'c13-owner', 'user', '" + WS + "', 'workspace', now(), now()), "
                        + "('c13-ra-reader', '" + TENANT_A + "', '0000-0000-0000-0031', 'c13-reader', 'user', '" + WS + "', 'workspace', now(), now()) "
                        + "on conflict do nothing");
    }

    private EntityExchangeResult<String> session(String token, String tenant, String workspace) {
        var request = this.client.post().uri("/api/w/" + workspace + "/_session").accept(MediaType.ALL);
        if (token != null) {
            request = request.header("Authorization", "Bearer " + token);
        }
        if (tenant != null) {
            request = request.header("X-Tenant", tenant);
        }
        return request.exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("Workspace Owner: 201 and the opening address on the WORKSPACE HOST, with a ticket; no cookie on the application")
    void theOwnerGetsATicketForTheWorkspaceHost() {
        EntityExchangeResult<String> result = session(FullContext.userToken(FullContext.REALM_A, "sub-c13-o"), TENANT_A, WS);
        assertThat(result.getStatus().value()).as("reponse: %s", result.getResponseBody()).isEqualTo(201);
        assertThat(result.getResponseBody()).contains("\"url\":\"https://" + WS + ".ws.graal.test/_graal/open?ticket=");
        assertThat(result.getResponseHeaders().get(HttpHeaders.SET_COOKIE)).isNull();
        assertThat(result.getResponseHeaders().getCacheControl()).isEqualTo("no-store");
    }

    @Test
    @DisplayName("Workspace Reader: refused, no cookie — opening a workspace means running code there")
    void aReaderIsRefused() {
        EntityExchangeResult<String> result = session(FullContext.userToken(FullContext.REALM_A, "sub-c13-r"), TENANT_A, WS);
        assertThat(result.getStatus().is4xxClientError()).as("reponse: %s", result.getResponseBody()).isTrue();
        assertThat(result.getResponseHeaders().get(HttpHeaders.SET_COOKIE)).isNull();
    }

    @Test
    @DisplayName("a user of the tenant without permission on this workspace: refused, no cookie")
    void aTenantUserWithoutRightIsRefused() {
        EntityExchangeResult<String> result = session(FullContext.userToken(FullContext.REALM_A, "sub-c"), TENANT_A, WS);
        assertThat(result.getStatus().is4xxClientError()).as("reponse: %s", result.getResponseBody()).isTrue();
        assertThat(result.getResponseHeaders().get(HttpHeaders.SET_COOKIE)).isNull();
    }

    @Test
    @DisplayName("another tenant: refused, through its own tenant as when posing as A")
    void anotherTenantIsRefused() {
        String bob = FullContext.userToken(FullContext.REALM_B, "sub-b");
        EntityExchangeResult<String> own = session(bob, FullContext.TENANT_B, WS);
        assertThat(own.getStatus().is4xxClientError()).as("reponse: %s", own.getResponseBody()).isTrue();
        assertThat(own.getResponseHeaders().get(HttpHeaders.SET_COOKIE)).isNull();
        EntityExchangeResult<String> forged = session(bob, TENANT_A, WS);
        assertThat(forged.getStatus().is4xxClientError()).as("reponse: %s", forged.getResponseBody()).isTrue();
        assertThat(forged.getResponseHeaders().get(HttpHeaders.SET_COOKIE)).isNull();
    }

    @Test
    @DisplayName("without a token: 401; on the workspace host without a cookie: 401, the workspace is not reached")
    void anonymousGetsNothing() {
        assertThat(session(null, TENANT_A, WS).getStatus().value()).isEqualTo(401);
        EntityExchangeResult<String> proxied = this.client.get().uri("/").header(HttpHeaders.HOST, WS + ".ws.graal.test").exchange()
                .expectBody(String.class).returnResult();
        assertThat(proxied.getStatus().value()).isEqualTo(401);
        // On the application's host, /api/w/ relays nothing.
        assertThat(this.client.get().uri("/api/w/" + WS + "/").exchange().expectBody(String.class).returnResult()
                .getStatus().is4xxClientError()).isTrue();
    }

    @Test
    @DisplayName("the ticket is exchanged ONCE for a host-only cookie; with it, the request goes to the workspace (502: no cluster here)")
    void theTicketOpensTheRelay() {
        EntityExchangeResult<String> opened = session(FullContext.userToken(FullContext.REALM_A, "sub-c13-o"), TENANT_A, WS);
        String body = opened.getResponseBody();
        String url = body.substring(body.indexOf("https://"), body.indexOf('"', body.indexOf("https://")));
        URI open = URI.create(url);
        String pathAndQuery = open.getRawPath() + "?" + open.getRawQuery();
        EntityExchangeResult<String> exchanged = this.client.get().uri(pathAndQuery).header(HttpHeaders.HOST, open.getHost())
                .exchange().expectBody(String.class).returnResult();
        assertThat(exchanged.getStatus().value()).as("reponse: %s", exchanged.getResponseBody()).isEqualTo(303);
        String cookie = exchanged.getResponseHeaders().getFirst(HttpHeaders.SET_COOKIE);
        assertThat(cookie).startsWith("__Host-graal_ws=").doesNotContainIgnoringCase("Domain");
        assertThat(this.client.get().uri(pathAndQuery).header(HttpHeaders.HOST, open.getHost()).exchange().expectBody(String.class).returnResult().getStatus().value())
                .as("ticket replayed").isEqualTo(401);
        EntityExchangeResult<String> proxied = this.client.get().uri("/").header(HttpHeaders.HOST, open.getHost())
                .header(HttpHeaders.COOKIE, cookie.split(";", 2)[0]).exchange().expectBody(String.class).returnResult();
        assertThat(proxied.getStatus().value()).as("reponse: %s", proxied.getResponseBody()).isEqualTo(502);
    }

    @Test
    @DisplayName("the chain decides on the RAW Host: a Forwarded to a workspace host does not open the API; a token does not open it on a workspace's host")
    void theApiIsNeverReachableThroughAWorkspaceHost() {
        // Application host, forged Forwarded to a workspace host: the API still requires a token.
        assertThat(this.client.get().uri("/api/v1/projects")
                .header("Forwarded", "host=" + WS + ".ws.graal.test").header("X-Forwarded-Host", WS + ".ws.graal.test")
                .header("X-Tenant", TENANT_A).exchange().expectBody(String.class).returnResult().getStatus().value()).isEqualTo(401);
        // A workspace's host, with a valid administrator token: the relay answers (401, no session), never the API.
        EntityExchangeResult<String> viaWorkspace = this.client.get().uri("/api/v1/projects")
                .header(HttpHeaders.HOST, WS + ".ws.graal.test")
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .header("X-Tenant", TENANT_A).exchange().expectBody(String.class).returnResult();
        assertThat(viaWorkspace.getStatus().value()).as("reponse: %s", viaWorkspace.getResponseBody()).isEqualTo(401);
        assertThat(viaWorkspace.getResponseBody()).contains("workspace session");
        // Nested host under the workspace domain: 404.
        assertThat(this.client.get().uri("/actuator/health").header(HttpHeaders.HOST, "a.b.ws.graal.test").exchange()
                .expectBody(String.class).returnResult().getStatus().value()).isEqualTo(404);
    }

    /** The routes of graal-api, and those of the other components it serves, NEVER to be reached on a workspace host. */
    static final List<String> GRAAL_ROUTES = List.of("/api/v1/projects", "/api/v1/tenants/" + TENANT_A + "?attribute=realm",
            "/iceberg/v1/config", "/mlflow/" + TENANT_A + "/c7-project-a/api/2.0/mlflow/experiments/search",
            "/push", "/actuator/health", "/actuator/prometheus", "/actuator/info", "/docs/index.html");

    @Test
    @DisplayName("workspace host: NO graal-api route, whatever the token — only the relay answers (401 without a session, the tool otherwise)")
    void noGraalRouteIsServedOnAWorkspaceHost() {
        String host = WS + ".ws.graal.test";
        List<String> tokens = java.util.Arrays.asList(null, FullContext.userToken(FullContext.REALM_A, "sub-a"), FullContext.platformAdminToken());
        for (String path : GRAAL_ROUTES) {
            for (String token : tokens) {
                var request = this.client.get().uri(path).header(HttpHeaders.HOST, host).header("X-Tenant", TENANT_A);
                if (token != null) {
                    request = request.header("Authorization", "Bearer " + token);
                }
                EntityExchangeResult<String> result = request.exchange().expectBody(String.class).returnResult();
                assertThat(result.getStatus().value()).as("%s (token: %s): %s", path, token != null, result.getResponseBody()).isEqualTo(401);
                assertThat(result.getResponseBody()).as("%s: answer from the relay, not from graal-api", path).contains("workspace session");
            }
        }
        // Over WebSocket (graal-api's notification channel is /push): the relay answers, not graal-api.
        EntityExchangeResult<String> push = this.client.get().uri("/push").header(HttpHeaders.HOST, host)
                .header("Upgrade", "websocket").header("Connection", "Upgrade").header("Sec-WebSocket-Version", "13")
                .header("Sec-WebSocket-Key", java.util.Base64.getEncoder().encodeToString(java.util.UUID.randomUUID().toString().substring(0, 16).getBytes(java.nio.charset.StandardCharsets.US_ASCII))).header("Origin", "https://" + host)
                .exchange().expectBody(String.class).returnResult();
        assertThat(push.getStatus().value()).isEqualTo(401);

        // WITH a valid session of the workspace: the request goes to the TOOL (502 here, no cluster), never to graal-api.
        EntityExchangeResult<String> opened = session(FullContext.userToken(FullContext.REALM_A, "sub-c13-o"), TENANT_A, WS);
        String body = opened.getResponseBody();
        URI open = URI.create(body.substring(body.indexOf("https://"), body.indexOf('"', body.indexOf("https://"))));
        String cookie = this.client.get().uri(open.getRawPath() + "?" + open.getRawQuery()).header(HttpHeaders.HOST, host)
                .exchange().expectBody(String.class).returnResult().getResponseHeaders().getFirst(HttpHeaders.SET_COOKIE).split(";", 2)[0];
        for (String path : GRAAL_ROUTES) {
            EntityExchangeResult<String> relayed = this.client.get().uri(path).header(HttpHeaders.HOST, host)
                    .header(HttpHeaders.COOKIE, cookie).header("Authorization", "Bearer " + FullContext.platformAdminToken())
                    .exchange().expectBody(String.class).returnResult();
            assertThat(relayed.getStatus().value()).as("%s with a session: %s", path, relayed.getResponseBody()).isEqualTo(502);
            assertThat(relayed.getResponseBody()).contains("workspace not reachable");
        }
    }

    @Test
    @DisplayName("a type not carried over (sas-studio; zeppelin has been served since 2026-10-19): 501 feature_disabled, even for the administrator")
    void anUnservedTypeIsFeatureDisabled() {
        EntityExchangeResult<String> result = session(FullContext.userToken(FullContext.REALM_A, "sub-a"), TENANT_A, WS_SAS);
        assertThat(result.getStatus().value()).as("reponse: %s", result.getResponseBody()).isEqualTo(501);
        assertThat(result.getResponseBody()).contains("feature_disabled");
    }
}
