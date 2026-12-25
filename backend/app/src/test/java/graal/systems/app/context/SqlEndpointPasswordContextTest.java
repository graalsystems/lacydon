/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

package graal.systems.app.context;

import graal.systems.iam.adapter.RemoteUserRegistryAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * ADR 0138 and ADR 0139 TOGETHER, on the REAL context: the token a person creates through the API is the password of the
 * SQL endpoint, and nothing else is. The organization has no engine here, so an accepted password shows by the endpoint's
 * own answer about it; what a real engine then reads is proven by {@code SqlEndpointContainersTest}.
 */
@TestPropertySource(properties = {
        "graal.personal-tokens.enabled=true",
        "graal.lake.sql-endpoint.enabled=true",
        "graal.lake.sql-endpoint.host=" + SqlEndpointPasswordContextTest.SQL_HOST,
        // Every request asks again: a revocation is seen at once.
        "graal.lake.sql-endpoint.authentication-cache=PT0S",
        // The endpoint only starts on the REST catalog of the lake, which nothing asks here.
        "graal.iceberg.catalog=rest",
        "graal.iceberg.polaris.url=http://127.0.0.1:1",
        "graal.iceberg.polaris.reconcile-interval=PT0S",
        "graal.iceberg.oidc.issuer=http://iceberg.graal.test"})
class SqlEndpointPasswordContextTest extends FullContextTest {

    static final String SQL_HOST = "sql.graal.test";
    static final String ACCEPTED = "no data warehouse with a dedicated SQL engine is running for you";
    static final JsonMapper JSON = JsonMapper.builder().build();

    @DynamicPropertySource
    static void catalog(DynamicPropertyRegistry registry) throws GeneralSecurityException {
        KeyPairGenerator curve = KeyPairGenerator.getInstance("EC");
        curve.initialize(new ECGenParameterSpec("secp256r1"));
        String key = Base64.getMimeEncoder().encodeToString(curve.generateKeyPair().getPrivate().getEncoded());
        registry.add("graal.iceberg.oidc.signing-key", () -> "-----BEGIN PRIVATE KEY-----\n" + key + "\n-----END PRIVATE KEY-----");
    }

    @MockitoBean
    RemoteUserRegistryAdapter keycloak;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        Mockito.when(this.keycloak.isAccountActive(any(), anyString())).thenReturn(Mono.just(true));
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_iam.personal_token");
    }

    private static String alice() {
        return "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    /** As a BI tool sends it: any user name, and the password. */
    private static String basic(String password) {
        return "Basic " + Base64.getEncoder().encodeToString(("whoever:" + password).getBytes(StandardCharsets.UTF_8));
    }

    private EntityExchangeResult<String> api(HttpMethod method, String uri, String body) {
        WebTestClient.RequestBodySpec spec = this.client.method(method).uri(uri)
                .header(HttpHeaders.AUTHORIZATION, alice()).header("X-Tenant", FullContext.TENANT_A);
        return (body == null ? spec : spec.contentType(MediaType.APPLICATION_JSON).bodyValue(body))
                .exchange().expectBody(String.class).returnResult();
    }

    /** A request of the endpoint's host, as the ingress hands it over: TLS ended there. */
    private EntityExchangeResult<String> sql(HttpMethod method, String uri, String authorization, boolean tls) {
        WebTestClient.RequestBodySpec spec = this.client.method(method).uri(uri).header(HttpHeaders.HOST, SQL_HOST);
        if (tls) {
            spec.header("X-Forwarded-Proto", "https");
        }
        if (authorization != null) {
            spec.header(HttpHeaders.AUTHORIZATION, authorization);
        }
        return (method == HttpMethod.POST ? spec.contentType(MediaType.TEXT_PLAIN).bodyValue("select 1") : spec)
                .exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> statement(String authorization) {
        return sql(HttpMethod.POST, "/v1/statement", authorization, true);
    }

    @Test
    @DisplayName("the token created through the API is accepted; altered, revoked, or the access token of the browser: 401")
    void theTokenIsThePassword() {
        EntityExchangeResult<String> created = api(HttpMethod.POST, "/api/v1/me/tokens", "{\"name\":\"bi\",\"scopes\":[\"lake:query\"]}");
        assertThat(created.getStatus().value()).as("%s", created.getResponseBody()).isEqualTo(201);
        JsonNode token = JSON.readTree(created.getResponseBody());
        String password = token.get("token").asString();

        for (String authorization : new String[]{basic(password), "Bearer " + password}) {
            EntityExchangeResult<String> accepted = statement(authorization);
            assertThat(accepted.getStatus().value()).as("%s", accepted.getResponseBody()).isEqualTo(200);
            assertThat(accepted.getResponseBody()).contains(ACCEPTED);
        }
        for (String wrong : new String[]{null, basic(password + "x"), basic("c7-user-a"), alice(),
                basic(FullContext.userToken(FullContext.REALM_A, "sub-a"))}) {
            EntityExchangeResult<String> refused = statement(wrong);
            assertThat(refused.getStatus().value()).as("%s: %s", wrong, refused.getResponseBody()).isEqualTo(401);
            // The endpoint's own refusal, not that of the API.
            assertThat(refused.getResponseHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Basic realm=\"graal\"");
        }

        assertThat(api(HttpMethod.DELETE, "/api/v1/me/tokens/" + token.get("id").asString(), null).getStatus().value()).isEqualTo(204);
        assertThat(statement(basic(password)).getStatus().value()).as("once revoked").isEqualTo(401);
    }

    @Test
    @DisplayName("the endpoint's host serves nothing of the API, its paths do not exist on the API's, and in clear it refuses")
    void twoHosts() {
        assertThat(sql(HttpMethod.GET, "/v1/info", null, true).getResponseBody()).contains("nodeVersion");
        for (String uri : new String[]{"/api/v1/me", "/api/v1/me/tokens", "/actuator/health", "/", "/iceberg/v1/config"}) {
            assertThat(sql(HttpMethod.GET, uri, alice(), true).getStatus().value()).as(uri).isEqualTo(404);
        }
        assertThat(api(HttpMethod.POST, "/v1/statement", "\"select 1\"").getStatus().value()).isEqualTo(404);
        assertThat(sql(HttpMethod.POST, "/v1/statement", basic("x"), false).getStatus().value()).isEqualTo(403);
    }
}
