package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.ConflictException;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.iam.FederatedIdentityLink;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.adapter.RemoteUserRegistryAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * ADR 0121 on the REAL context (full {@code graal-api}, PostgreSQL Testcontainers): a tenant's SCIM server
 * as Microsoft Entra calls it, and its administration.
 *
 * <p>Keycloak is simulated where the other context tests simulate it: the {@link RemoteUserRegistryAdapter} port
 * ({@code @MockitoBean}, like {@code MfaPolicyContextTest}), backed by an in-memory realm ({@link FakeRealm}) that holds
 * the accounts, their state and their federated links — and refuses, like Keycloak, an identity already linked to another
 * account. The real Keycloak adapter is proven against a real Keycloak by {@code KeycloakScimProvisioningLiveTest}.</p>
 */
class ScimContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String TENANT_B = FullContext.TENANT_B;
    static final String BASE = "/api/v1/scim/v2/";
    static final String ENTRA = "c7-idp-entra";
    static final String LDAP = "c7-idp-ldap";
    static final MediaType SCIM = MediaType.parseMediaType("application/scim+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");
    static final MediaType GROUP = MediaType.parseMediaType("application/vnd.graal.systems.v1.group+json");
    static final String PATCH_OP = "\"schemas\":[\"urn:ietf:params:scim:api:messages:2.0:PatchOp\"]";
    static final JsonMapper JSON = JsonMapper.builder().build();

    @MockitoBean
    RemoteUserRegistryAdapter keycloak;

    final FakeRealm realm = new FakeRealm();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql(
                "insert into s_iam.identity_provider(id, tenant_id, type, name, client_id, client_secret, created, updated) values "
                        + "('" + ENTRA + "', '" + TENANT_A + "', 'microsoft', 'Entra', 'client', 'test-secret', now(), now()), "
                        + "('" + LDAP + "', '" + TENANT_A + "', 'ldap', 'Directory', null, null, now(), now()) on conflict do nothing");
        this.realm.wire(this.keycloak);
    }

    @AfterEach
    void clean() {
        FullContext.sql(
                "delete from s_iam.role_assignment where tenant_id = '" + TENANT_A + "' and id like 'scim-%'",
                "delete from s_iam.group_member where tenant_id = '" + TENANT_A + "' and group_id in (select id from s_iam.\"group\" where tenant_id = '"
                        + TENANT_A + "' and (metadata like '%\"origin\":\"scim\"%' or id like 'scim-%'))",
                "delete from s_iam.\"group\" where tenant_id = '" + TENANT_A + "' and (metadata like '%\"origin\":\"scim\"%' or id like 'scim-%')",
                "delete from s_iam.group_member where tenant_id = '" + TENANT_A + "' and user_id in (select id from s_iam.\"user\" where tenant_id = '"
                        + TENANT_A + "' and (origin = 'scim' or id like 'scim-%'))",
                "delete from s_iam.\"user\" where tenant_id = '" + TENANT_A + "' and (origin = 'scim' or id like 'scim-%')",
                "delete from s_iam.scim_configuration",
                "delete from s_iam.identity_provider where id in ('" + ENTRA + "', '" + LDAP + "')");
    }

    // --- administration ----------------------------------------------------------------------------------------

    private WebTestClient.RequestBodySpec admin(HttpMethod method, String uri, String subject) {
        return this.client.method(method).uri(uri)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + FullContext.userToken(FullContext.REALM_A, subject))
                .header("X-Tenant", TENANT_A);
    }

    private EntityExchangeResult<String> adminCall(HttpMethod method, String uri, String subject, String body) {
        WebTestClient.RequestBodySpec spec = admin(method, uri, subject).accept(MediaType.APPLICATION_JSON);
        return (body == null ? spec : spec.contentType(MediaType.APPLICATION_JSON).bodyValue(body))
                .exchange().expectBody(String.class).returnResult();
    }

    /** Arms SCIM for tenant A (link provider: Entra) and returns the token, shown once. */
    private String arm() {
        EntityExchangeResult<String> bound = adminCall(HttpMethod.PUT, "/api/v1/scim/configuration", "sub-a", "{\"identity_provider_id\":\"" + ENTRA + "\"}");
        assertThat(bound.getStatus().value()).as("PUT: %s", bound.getResponseBody()).isEqualTo(200);
        EntityExchangeResult<String> token = adminCall(HttpMethod.POST, "/api/v1/scim/configuration/token", "sub-a", null);
        assertThat(token.getStatus().value()).as("POST token: %s", token.getResponseBody()).isEqualTo(200);
        return json(token).get("token").asString();
    }

    // --- server SCIM ------------------------------------------------------------------------------------------

    private EntityExchangeResult<String> scim(HttpMethod method, String tenant, String path, String authorization, String body) {
        WebTestClient.RequestBodySpec spec = this.client.method(method).uri(BASE + tenant + path).accept(SCIM);
        if (authorization != null) {
            spec = spec.header(HttpHeaders.AUTHORIZATION, authorization);
        }
        return (body == null ? spec : spec.contentType(SCIM).bodyValue(body))
                .exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> scim(HttpMethod method, String path, String token, String body) {
        return scim(method, TENANT_A, path, "Bearer " + token, body);
    }

    private static JsonNode json(EntityExchangeResult<String> result) {
        return JSON.readTree(result.getResponseBody());
    }

    private static String entraUser(String userName, String objectId, String given, String family, String mail) {
        return "{\"schemas\":[\"urn:ietf:params:scim:schemas:core:2.0:User\",\"urn:ietf:params:scim:schemas:extension:enterprise:2.0:User\"],"
                + "\"externalId\":\"" + objectId + "\",\"userName\":\"" + userName + "\",\"active\":true,"
                + "\"displayName\":\"" + given + " " + family + "\",\"title\":\"Engineer\","
                + "\"emails\":[{\"primary\":true,\"type\":\"work\",\"value\":\"" + mail + "\"}],"
                + "\"meta\":{\"resourceType\":\"User\"},\"name\":{\"formatted\":\"" + given + " " + family + "\",\"familyName\":\"" + family
                + "\",\"givenName\":\"" + given + "\"},"
                + "\"urn:ietf:params:scim:schemas:extension:enterprise:2.0:User\":{\"department\":\"Data\"}}";
    }

    private String create(String token, String userName, String objectId) {
        EntityExchangeResult<String> created = scim(HttpMethod.POST, "/Users", token,
                entraUser(userName, objectId, "Ada", "Lovelace", userName));
        assertThat(created.getStatus().value()).as("POST /Users: %s", created.getResponseBody()).isEqualTo(201);
        return json(created).get("id").asString();
    }

    @Test
    @DisplayName("IDENTICAL 401 without a token, wrong token, JWT token, malformed token, unknown tenant, SCIM not armed; never the token in the database")
    void everyAuthenticationFailureIsTheSame401() throws Exception {
        String token = arm();
        assertThat(scim(HttpMethod.GET, "/Users", token, null).getStatus().value()).as("control: the right token").isEqualTo(200);

        List<EntityExchangeResult<String>> refused = List.of(
                scim(HttpMethod.GET, TENANT_A, "/Users", null, null),
                scim(HttpMethod.GET, TENANT_A, "/Users", "Bearer graal_scim_faux", null),
                scim(HttpMethod.GET, TENANT_A, "/Users", "Bearer " + token.substring(0, token.length() - 1) + "x", null),
                scim(HttpMethod.GET, TENANT_A, "/Users", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"), null),
                scim(HttpMethod.GET, TENANT_A, "/Users", "Bearer a b c", null),
                scim(HttpMethod.GET, TENANT_A, "/Users", "Basic " + token, null),
                scim(HttpMethod.GET, "tenant-unknown", "/Users", "Bearer " + token, null),
                scim(HttpMethod.GET, TENANT_B, "/Users", "Bearer " + token, null),
                scim(HttpMethod.POST, TENANT_B, "/Users", "Bearer " + token, entraUser("x@b.test", "oid-x", "X", "Y", "x@b.test")),
                scim(HttpMethod.GET, TENANT_A, "/ServiceProviderConfig", null, null));
        String first = refused.getFirst().getResponseBody();
        for (EntityExchangeResult<String> result : refused) {
            assertThat(result.getStatus().value()).as("%s", result.getUrl()).isEqualTo(401);
            assertThat(result.getResponseBody()).as("same body").isEqualTo(first);
            assertThat(result.getResponseHeaders().getContentType()).isNotNull();
            assertThat(result.getResponseHeaders().getContentType().isCompatibleWith(SCIM)).isTrue();
            assertThat(result.getResponseHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).startsWith("Bearer");
        }
        assertThat(first).contains("urn:ietf:params:scim:api:messages:2.0:Error").contains("\"status\":\"401\"");
        assertThat(this.realm.accounts).as("nothing created on B's side").isEmpty();

        // Only the SHA-256 digest is kept.
        String stored = FullContext.queryString("select token_hash from s_iam.scim_configuration where tenant_id = '" + TENANT_A + "'");
        assertThat(stored).isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8))));
        assertThat(FullContext.queryString("select count(*)::text from s_iam.scim_configuration where token_hash like '%" + token.substring(11, 30) + "%'"))
                .isEqualTo("0");
    }

    @Test
    @DisplayName("administration: /tenant/admin only; token shown once; rotation (the old one refused); disarming; linking IdP checked")
    void administration() {
        for (HttpMethod method : new HttpMethod[]{HttpMethod.GET, HttpMethod.PUT, HttpMethod.DELETE}) {
            assertThat(adminCall(method, "/api/v1/scim/configuration", "sub-c", method == HttpMethod.PUT ? "{}" : null).getStatus().value())
                    .as("carole, %s", method).isEqualTo(403);
        }
        assertThat(adminCall(HttpMethod.POST, "/api/v1/scim/configuration/token", "sub-c", null).getStatus().value()).isEqualTo(403);

        JsonNode none = json(adminCall(HttpMethod.GET, "/api/v1/scim/configuration", "sub-a", null));
        assertThat(none.get("armed").asBoolean()).isFalse();
        assertThat(none.get("path").asString()).isEqualTo("/api/v1/scim/v2/" + TENANT_A);

        assertThat(adminCall(HttpMethod.PUT, "/api/v1/scim/configuration", "sub-a", "{\"identity_provider_id\":\"unknown\"}").getResponseBody())
                .contains("SCIM_IDENTITY_PROVIDER_INVALID");
        EntityExchangeResult<String> ldap = adminCall(HttpMethod.PUT, "/api/v1/scim/configuration", "sub-a", "{\"identity_provider_id\":\"" + LDAP + "\"}");
        assertThat(ldap.getStatus().value()).isEqualTo(400);
        assertThat(ldap.getResponseBody()).contains("SCIM_IDENTITY_PROVIDER_INVALID");

        String first = arm();
        assertThat(first).startsWith("graal_scim_").hasSizeGreaterThan(50);
        JsonNode armed = json(adminCall(HttpMethod.GET, "/api/v1/scim/configuration", "sub-a", null));
        assertThat(armed.get("armed").asBoolean()).isTrue();
        assertThat(armed.get("identity_provider_id").asString()).isEqualTo(ENTRA);
        assertThat(armed.get("token_last4").asString()).isEqualTo(first.substring(first.length() - 4));
        assertThat(armed.toString()).doesNotContain(first).doesNotContain("token_hash");

        String second = json(adminCall(HttpMethod.POST, "/api/v1/scim/configuration/token", "sub-a", null)).get("token").asString();
        assertThat(second).isNotEqualTo(first);
        assertThat(scim(HttpMethod.GET, "/Users", first, null).getStatus().value()).as("the old token").isEqualTo(401);
        assertThat(scim(HttpMethod.GET, "/Users", second, null).getStatus().value()).as("the new one").isEqualTo(200);
        JsonNode used = json(adminCall(HttpMethod.GET, "/api/v1/scim/configuration", "sub-a", null));
        assertThat(used.get("last_used")).as("last use recorded").isNotNull();

        assertThat(adminCall(HttpMethod.DELETE, "/api/v1/scim/configuration", "sub-a", null).getStatus().value()).isEqualTo(204);
        assertThat(scim(HttpMethod.GET, "/Users", second, null).getStatus().value()).as("disarmed").isEqualTo(401);
        assertThat(json(adminCall(HttpMethod.GET, "/api/v1/scim/configuration", "sub-a", null)).get("armed").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("Entra's connection test (filter on an unknown GUID: empty 200), discovery, unsupported filter: 400 invalidFilter")
    void connectionTestAndDiscovery() {
        String token = arm();
        EntityExchangeResult<String> probe = scim(HttpMethod.GET, "/Users?filter=" + encode("userName eq \"" + UUID.randomUUID() + "\""), token, null);
        assertThat(probe.getStatus().value()).isEqualTo(200);
        JsonNode list = json(probe);
        assertThat(list.get("schemas").get(0).asString()).isEqualTo("urn:ietf:params:scim:api:messages:2.0:ListResponse");
        assertThat(list.get("totalResults").asInt()).isZero();
        assertThat(list.get("Resources").size()).isZero();
        assertThat(list.get("startIndex").asInt()).isEqualTo(1);

        JsonNode spc = json(scim(HttpMethod.GET, "/ServiceProviderConfig", token, null));
        assertThat(spc.get("patch").get("supported").asBoolean()).isTrue();
        assertThat(spc.get("bulk").get("supported").asBoolean()).isFalse();
        assertThat(spc.get("filter").get("maxResults").asInt()).isEqualTo(100);
        assertThat(spc.get("authenticationSchemes").get(0).get("type").asString()).isEqualTo("oauthbearertoken");
        assertThat(json(scim(HttpMethod.GET, "/ResourceTypes", token, null)).get("totalResults").asInt()).isEqualTo(2);
        assertThat(json(scim(HttpMethod.GET, "/Schemas", token, null)).get("Resources").size()).isEqualTo(2);

        EntityExchangeResult<String> unsupported = scim(HttpMethod.GET, "/Users?filter=" + encode("userName co \"ada\""), token, null);
        assertThat(unsupported.getStatus().value()).isEqualTo(400);
        assertThat(json(unsupported).get("scimType").asString()).isEqualTo("invalidFilter");
    }

    @Test
    @DisplayName("user: POST (account without a password, linked by the oid), GET, Entra filters, PATCH (Entra shapes, boolean as a string), PUT, DELETE")
    void userLifecycle() {
        String token = arm();
        String oid = UUID.randomUUID().toString();
        EntityExchangeResult<String> created = scim(HttpMethod.POST, "/Users", token, entraUser("Ada.Lovelace@A.test", oid, "Ada", "Lovelace", "ada@a.test"));
        assertThat(created.getStatus().value()).as("%s", created.getResponseBody()).isEqualTo(201);
        JsonNode ada = json(created);
        String id = ada.get("id").asString();
        assertThat(created.getResponseHeaders().getLocation()).isNotNull();
        assertThat(created.getResponseHeaders().getLocation().toString()).endsWith(BASE + TENANT_A + "/Users/" + id);
        assertThat(ada.get("userName").asString()).isEqualTo("Ada.Lovelace@A.test");
        assertThat(ada.get("externalId").asString()).isEqualTo(oid);
        assertThat(ada.get("active").asBoolean()).isTrue();
        assertThat(ada.get("meta").get("resourceType").asString()).isEqualTo("User");

        // The realm account: without password, active, linked to (Entra, oid); the graal record: origin scim.
        String remote = FullContext.queryString("select remote_user_id from s_iam.\"user\" where id = '" + id + "'");
        User account = this.realm.accounts.get(remote);
        assertThat(account).isNotNull();
        assertThat(account.getPassword()).isNull();
        assertThat(account.getUsername()).isEqualTo("ada.lovelace@a.test");
        assertThat(this.realm.enabled.get(remote)).isTrue();
        assertThat(this.realm.links.get(remote)).containsExactly(new FederatedIdentityLink(ENTRA, oid, "Ada.Lovelace@A.test"));
        assertThat(FullContext.queryString("select origin from s_iam.\"user\" where id = '" + id + "'")).isEqualTo("scim");
        assertThat(FullContext.queryString("select metadata from s_iam.\"user\" where id = '" + id + "'")).contains(oid);

        assertThat(json(scim(HttpMethod.GET, "/Users/" + id, token, null)).get("id").asString()).isEqualTo(id);
        for (String filter : new String[]{"userName eq \"ada.lovelace@a.test\"", "externalId eq \"" + oid + "\"",
                "emails[type eq \"work\"].value eq \"ada@a.test\"", "urn:ietf:params:scim:schemas:core:2.0:User:userName eq \"Ada.Lovelace@A.test\""}) {
            JsonNode found = json(scim(HttpMethod.GET, "/Users?filter=" + encode(filter), token, null));
            assertThat(found.get("totalResults").asInt()).as(filter).isEqualTo(1);
            assertThat(found.get("Resources").get(0).get("id").asString()).as(filter).isEqualTo(id);
        }

        // Deactivation, like Entra: op capitalized, boolean as a STRING.
        EntityExchangeResult<String> disabled = scim(HttpMethod.PATCH, "/Users/" + id, token,
                "{" + PATCH_OP + ",\"Operations\":[{\"op\":\"Replace\",\"path\":\"active\",\"value\":\"False\"}]}");
        assertThat(disabled.getStatus().value()).as("%s", disabled.getResponseBody()).isEqualTo(200);
        assertThat(json(disabled).get("active").asBoolean()).isFalse();
        assertThat(this.realm.enabled.get(remote)).as("Keycloak account disabled").isFalse();
        assertThat(FullContext.queryString("select locked::text from s_iam.\"user\" where id = '" + id + "'")).isEqualTo("true");

        // Reactivation and first name, without path (keys as paths); then the address by emails[type eq "work"].value.
        EntityExchangeResult<String> enabled = scim(HttpMethod.PATCH, "/Users/" + id, token,
                "{" + PATCH_OP + ",\"Operations\":[{\"op\":\"replace\",\"value\":{\"active\":true,\"name.givenName\":\"Augusta\"}},"
                        + "{\"op\":\"Add\",\"path\":\"emails[type eq \\\"work\\\"].value\",\"value\":\"augusta@a.test\"},"
                        + "{\"op\":\"Replace\",\"path\":\"urn:ietf:params:scim:schemas:extension:enterprise:2.0:User:department\",\"value\":\"R&D\"}]}");
        assertThat(enabled.getStatus().value()).as("%s", enabled.getResponseBody()).isEqualTo(200);
        assertThat(json(enabled).get("active").asBoolean()).isTrue();
        assertThat(json(enabled).get("name").get("givenName").asString()).isEqualTo("Augusta");
        assertThat(json(enabled).get("emails").get(0).get("value").asString()).isEqualTo("augusta@a.test");
        assertThat(this.realm.enabled.get(remote)).isTrue();
        assertThat(this.realm.accounts.get(remote).getFirstname()).as("profile pushed to Keycloak").isEqualTo("Augusta");
        assertThat(FullContext.queryString("select locked::text from s_iam.\"user\" where id = '" + id + "'")).isEqualTo("false");

        EntityExchangeResult<String> replaced = scim(HttpMethod.PUT, "/Users/" + id, token, entraUser("Ada.Lovelace@A.test", oid, "Ada", "King", "ada@a.test"));
        assertThat(replaced.getStatus().value()).as("%s", replaced.getResponseBody()).isEqualTo(200);
        assertThat(json(replaced).get("name").get("familyName").asString()).isEqualTo("King");

        // A role assignment on a project: deletion forgets it.
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                + "('scim-ra-ada', '" + TENANT_A + "', '0000-0000-0000-0005', '" + id + "', 'user', 'c7-project-a', 'project', now(), now())");
        assertThat(scim(HttpMethod.DELETE, "/Users/" + id, token, null).getStatus().value()).isEqualTo(204);
        assertThat(this.realm.accounts).as("Keycloak account deleted").doesNotContainKey(remote);
        assertThat(FullContext.queryString("select count(*)::text from s_iam.\"user\" where id = '" + id + "'")).isEqualTo("0");
        assertThat(FullContext.queryString("select count(*)::text from s_iam.role_assignment where principal_id = '" + id + "'")).isEqualTo("0");
        EntityExchangeResult<String> gone = scim(HttpMethod.GET, "/Users/" + id, token, null);
        assertThat(gone.getStatus().value()).isEqualTo(404);
        assertThat(gone.getResponseBody()).contains("urn:ietf:params:scim:api:messages:2.0:Error");
        assertThat(scim(HttpMethod.DELETE, "/Users/" + id, token, null).getStatus().value()).isEqualTo(404);

        // The tenant's audit log: SCIM actor.
        assertThat(FullContext.queryString("select count(*)::text from s_iam.audit_action where tenant_id = '" + TENANT_A
                + "' and principal_type = 'SCIM' and actor = 'SCIM' and principal_name = 'scim' and method = 'DELETE' and http_status = 204 and path = '"
                + BASE + TENANT_A + "/Users/" + id + "'")).isEqualTo("1");
    }

    @Test
    @DisplayName("adoption of one of the tenant's accounts (in the database, then from the realm only); 409 uniqueness if it is linked to ANOTHER identity or already provisioned")
    void adoption() {
        String token = arm();
        // Grace has already signed in through SSO (graal record + realm account, without Entra link).
        this.realm.account("kc-grace", "grace@a.test", "grace@a.test");
        FullContext.sql("insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, origin, locked, created, updated) values "
                + "('scim-grace', '" + TENANT_A + "', 'kc-grace', 'grace@a.test', '***************', 'grace@a.test', 'sso', false, now(), now())");
        String gOid = UUID.randomUUID().toString();
        EntityExchangeResult<String> adopted = scim(HttpMethod.POST, "/Users", token, entraUser("Grace@A.test", gOid, "Grace", "Hopper", "grace@a.test"));
        assertThat(adopted.getStatus().value()).as("%s", adopted.getResponseBody()).isEqualTo(201);
        assertThat(json(adopted).get("id").asString()).as("the same account, not a duplicate").isEqualTo("scim-grace");
        assertThat(this.realm.created).as("no account created").isEmpty();
        assertThat(this.realm.links.get("kc-grace")).containsExactly(new FederatedIdentityLink(ENTRA, gOid, "Grace@A.test"));
        assertThat(FullContext.queryString("select origin from s_iam.\"user\" where id = 'scim-grace'")).isEqualTo("scim");

        EntityExchangeResult<String> twice = scim(HttpMethod.POST, "/Users", token, entraUser("grace@a.test", gOid, "Grace", "Hopper", "grace@a.test"));
        assertThat(twice.getStatus().value()).isEqualTo(409);
        assertThat(json(twice).get("scimType").asString()).isEqualTo("uniqueness");

        // Linus: an account linked to ANOTHER Entra identity — refused, nothing is touched.
        this.realm.account("kc-linus", "linus@a.test", "linus@a.test");
        this.realm.links.put("kc-linus", new CopyOnWriteArrayList<>(List.of(new FederatedIdentityLink(ENTRA, "another-person", "linus"))));
        FullContext.sql("insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, origin, locked, created, updated) values "
                + "('scim-linus', '" + TENANT_A + "', 'kc-linus', 'linus@a.test', '***************', 'linus@a.test', 'sso', false, now(), now())");
        EntityExchangeResult<String> taken = scim(HttpMethod.POST, "/Users", token, entraUser("linus@a.test", UUID.randomUUID().toString(), "Linus", "T", "linus@a.test"));
        assertThat(taken.getStatus().value()).as("%s", taken.getResponseBody()).isEqualTo(409);
        assertThat(json(taken).get("scimType").asString()).isEqualTo("uniqueness");
        assertThat(FullContext.queryString("select origin from s_iam.\"user\" where id = 'scim-linus'")).isEqualTo("sso");

        // Barbara only exists in the realm (prepared by hand): imported and adopted, without a new account.
        this.realm.account("kc-barbara", "barbara@a.test", "barbara@a.test");
        EntityExchangeResult<String> imported = scim(HttpMethod.POST, "/Users", token, entraUser("barbara@a.test", UUID.randomUUID().toString(), "Barbara", "Liskov", "barbara@a.test"));
        assertThat(imported.getStatus().value()).as("%s", imported.getResponseBody()).isEqualTo(201);
        String barbara = json(imported).get("id").asString();
        assertThat(FullContext.queryString("select remote_user_id from s_iam.\"user\" where id = '" + barbara + "'")).isEqualTo("kc-barbara");
        assertThat(this.realm.created).isEmpty();

        // A LOCKED account (the administrator of a subscription) is not adopted: the directory could then delete it.
        FullContext.sql("insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, origin, locked, created, updated) values "
                + "('scim-root', '" + TENANT_A + "', 'kc-root', 'root@a.test', '***************', 'root@a.test', 'sso', true, now(), now())");
        EntityExchangeResult<String> locked = scim(HttpMethod.POST, "/Users", token, entraUser("root@a.test", UUID.randomUUID().toString(), "R", "R", "root@a.test"));
        assertThat(locked.getStatus().value()).as("%s", locked.getResponseBody()).isEqualTo(409);
        assertThat(FullContext.queryString("select origin from s_iam.\"user\" where id = 'scim-root'")).isEqualTo("sso");

        // An Entra identity already linked to another account of the realm: the adapter refuses it (Keycloak does not), SCIM returns 409 and leaves nothing.
        EntityExchangeResult<String> stolen = scim(HttpMethod.POST, "/Users", token, entraUser("mallory@a.test", gOid, "M", "M", "mallory@a.test"));
        assertThat(stolen.getStatus().value()).as("%s", stolen.getResponseBody()).isEqualTo(409);
        assertThat(FullContext.queryString("select count(*)::text from s_iam.\"user\" where username = 'mallory@a.test'")).isEqualTo("0");
    }

    @Test
    @DisplayName("groups: POST with members, PATCH add/remove/replace and members[value eq …], unknown member 400, name taken 409, DELETE; graal API: 409 GROUP_MANAGED_BY_SCIM")
    void groups() {
        String token = arm();
        String u1 = create(token, "u1@a.test", UUID.randomUUID().toString());
        String u2 = create(token, "u2@a.test", UUID.randomUUID().toString());
        String u3 = create(token, "u3@a.test", UUID.randomUUID().toString());
        String gOid = UUID.randomUUID().toString();

        EntityExchangeResult<String> created = scim(HttpMethod.POST, "/Groups", token,
                "{\"schemas\":[\"urn:ietf:params:scim:schemas:core:2.0:Group\"],\"externalId\":\"" + gOid
                        + "\",\"displayName\":\"Data Insights\",\"members\":[{\"value\":\"" + u1 + "\"}]}");
        assertThat(created.getStatus().value()).as("%s", created.getResponseBody()).isEqualTo(201);
        String group = json(created).get("id").asString();
        assertThat(members(json(created))).containsExactly(u1);
        assertThat(FullContext.queryString("select metadata from s_iam.\"group\" where id = '" + group + "'")).contains("\"origin\":\"scim\"").contains(gOid);

        assertThat(members(patchGroup(token, group, "{\"op\":\"Add\",\"path\":\"members\",\"value\":[{\"value\":\"" + u2 + "\"},{\"value\":\"" + u3 + "\"}]}")))
                .containsExactlyInAnyOrder(u1, u2, u3);
        assertThat(members(patchGroup(token, group, "{\"op\":\"Remove\",\"path\":\"members\",\"value\":[{\"value\":\"" + u1 + "\"}]}")))
                .containsExactlyInAnyOrder(u2, u3);
        assertThat(members(patchGroup(token, group, "{\"op\":\"Remove\",\"path\":\"members[value eq \\\"" + u2 + "\\\"]\"}")))
                .containsExactly(u3);
        JsonNode renamed = patchGroup(token, group, "{\"op\":\"Replace\",\"path\":\"displayName\",\"value\":\"Data Insights 360\"}");
        assertThat(renamed.get("displayName").asString()).isEqualTo("Data Insights 360");
        JsonNode replaced = patchGroup(token, group, "{\"op\":\"replace\",\"value\":{\"displayName\":\"Insights\",\"members\":[{\"value\":\"" + u1 + "\"}]}}");
        assertThat(replaced.get("displayName").asString()).isEqualTo("Insights");
        assertThat(members(replaced)).containsExactly(u1);

        EntityExchangeResult<String> unknown = scim(HttpMethod.PATCH, "/Groups/" + group, token,
                "{" + PATCH_OP + ",\"Operations\":[{\"op\":\"Add\",\"path\":\"members\",\"value\":[{\"value\":\"person\"}]}]}");
        assertThat(unknown.getStatus().value()).as("%s", unknown.getResponseBody()).isEqualTo(400);
        assertThat(json(unknown).get("scimType").asString()).isEqualTo("invalidValue");

        JsonNode filtered = json(scim(HttpMethod.GET, "/Groups?excludedAttributes=members&filter=" + encode("displayName eq \"insights\""), token, null));
        assertThat(filtered.get("totalResults").asInt()).isEqualTo(1);
        assertThat(filtered.get("Resources").get(0).has("members")).isFalse();
        assertThat(json(scim(HttpMethod.GET, "/Groups?filter=" + encode("externalId eq \"" + gOid + "\""), token, null)).get("totalResults").asInt()).isEqualTo(1);

        // An INTERNAL group: invisible to the SCIM server, and its name is not adopted.
        FullContext.sql("insert into s_iam.\"group\"(id, tenant_id, name, created, updated, locked) values "
                + "('scim-internal', '" + TENANT_A + "', 'Internal team', now(), now(), false)");
        assertThat(json(scim(HttpMethod.GET, "/Groups?filter=" + encode("displayName eq \"Internal team\""), token, null)).get("totalResults").asInt()).isZero();
        assertThat(scim(HttpMethod.GET, "/Groups/scim-internal", token, null).getStatus().value()).isEqualTo(404);
        EntityExchangeResult<String> clash = scim(HttpMethod.POST, "/Groups", token, "{\"displayName\":\"internal team\"}");
        assertThat(clash.getStatus().value()).isEqualTo(409);
        assertThat(json(clash).get("scimType").asString()).isEqualTo("uniqueness");

        // The graal API: the SCIM group is read-only (ADR 0121 §4).
        EntityExchangeResult<String> patched = admin(HttpMethod.PATCH, "/api/v1/groups/" + group, "sub-a").accept(GROUP).contentType(PATCH)
                .bodyValue("[{\"op\":\"replace\",\"path\":\"/name\",\"value\":\"hijacked\"}]").exchange().expectBody(String.class).returnResult();
        assertThat(patched.getStatus().value()).as("%s", patched.getResponseBody()).isEqualTo(409);
        assertThat(patched.getResponseBody()).contains("GROUP_MANAGED_BY_SCIM");
        for (EntityExchangeResult<String> refused : List.of(
                admin(HttpMethod.PUT, "/api/v1/groups/" + group + "/users/" + u2, "sub-a").exchange().expectBody(String.class).returnResult(),
                admin(HttpMethod.DELETE, "/api/v1/groups/" + group + "/users/" + u1, "sub-a").exchange().expectBody(String.class).returnResult(),
                admin(HttpMethod.DELETE, "/api/v1/groups/" + group, "sub-a").exchange().expectBody(String.class).returnResult())) {
            assertThat(refused.getStatus().value()).as("%s %s", refused.getMethod(), refused.getUrl()).isEqualTo(409);
            assertThat(refused.getResponseBody()).contains("GROUP_MANAGED_BY_SCIM");
        }
        // … while an internal group remains modifiable.
        assertThat(admin(HttpMethod.PUT, "/api/v1/groups/scim-internal/users/" + u2, "sub-a").exchange().expectBody(String.class).returnResult()
                .getStatus().value()).isEqualTo(204);

        // A role given to the SCIM group, then its deletion by SCIM: the assignment goes with it.
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                + "('scim-ra-group', '" + TENANT_A + "', '0000-0000-0000-0005', '" + group + "', 'group', 'c7-project-a', 'project', now(), now())");
        assertThat(scim(HttpMethod.DELETE, "/Groups/" + group, token, null).getStatus().value()).isEqualTo(204);
        assertThat(FullContext.queryString("select count(*)::text from s_iam.\"group\" where id = '" + group + "'")).isEqualTo("0");
        assertThat(FullContext.queryString("select count(*)::text from s_iam.role_assignment where principal_id = '" + group + "'")).isEqualTo("0");
        assertThat(scim(HttpMethod.DELETE, "/Groups/scim-internal", token, null).getStatus().value()).as("an internal group cannot be deleted through SCIM").isEqualTo(404);
    }

    @Test
    @DisplayName("PUT of a group: replaces ALL the members; body too large: 413 in SCIM format; invalid JSON: 400 invalidSyntax")
    void replaceGroupAndLimits() {
        String token = arm();
        String u1 = create(token, "v1@a.test", UUID.randomUUID().toString());
        String u2 = create(token, "v2@a.test", UUID.randomUUID().toString());
        String group = json(scim(HttpMethod.POST, "/Groups", token, "{\"displayName\":\"Replaced\",\"members\":[{\"value\":\"" + u1 + "\"}]}")).get("id").asString();
        EntityExchangeResult<String> put = scim(HttpMethod.PUT, "/Groups/" + group, token,
                "{\"displayName\":\"Replaced\",\"members\":[{\"value\":\"" + u2 + "\"}]}");
        assertThat(put.getStatus().value()).as("%s", put.getResponseBody()).isEqualTo(200);
        assertThat(members(json(put))).containsExactly(u2);

        EntityExchangeResult<String> large = scim(HttpMethod.POST, "/Users", token, "{\"userName\":\"" + "x".repeat(1024 * 1024 + 10) + "\"}");
        assertThat(large.getStatus().value()).isEqualTo(413);
        assertThat(large.getResponseBody()).contains("urn:ietf:params:scim:api:messages:2.0:Error");
        EntityExchangeResult<String> broken = scim(HttpMethod.POST, "/Users", token, "{not json");
        assertThat(broken.getStatus().value()).isEqualTo(400);
        assertThat(json(broken).get("scimType").asString()).isEqualTo("invalidSyntax");
        EntityExchangeResult<String> nameless = scim(HttpMethod.POST, "/Users", token, "{\"externalId\":\"x\"}");
        assertThat(nameless.getStatus().value()).isEqualTo(400);
        assertThat(json(nameless).get("scimType").asString()).isEqualTo("invalidValue");
    }

    private JsonNode patchGroup(String token, String group, String operation) {
        EntityExchangeResult<String> result = scim(HttpMethod.PATCH, "/Groups/" + group, token, "{" + PATCH_OP + ",\"Operations\":[" + operation + "]}");
        assertThat(result.getStatus().value()).as("%s → %s", operation, result.getResponseBody()).isEqualTo(200);
        return json(result);
    }

    private static List<String> members(JsonNode group) {
        List<String> ids = new ArrayList<>();
        group.get("members").forEach(m -> ids.add(m.get("value").asString()));
        return ids;
    }

    /** The filter as is: WebTestClient encodes the query itself (an already encoded %22 would go out as %2522). */
    private static String encode(String value) {
        return value;
    }

    /** An in-memory Keycloak realm: accounts, state, federated links; an identity is linked to one account only. */
    static final class FakeRealm {
        final Map<String, User> accounts = new ConcurrentHashMap<>();
        final Map<String, Boolean> enabled = new ConcurrentHashMap<>();
        final Map<String, List<FederatedIdentityLink>> links = new ConcurrentHashMap<>();
        final List<String> created = new CopyOnWriteArrayList<>();

        void account(String id, String username, String email) {
            User user = new User();
            user.setRemoteUserId(id);
            user.setUsername(username);
            user.setEmail(email);
            user.setOrigin("sso");
            user.setMetadata(new graal.systems.core.Metadata());
            this.accounts.put(id, user);
            this.enabled.put(id, true);
        }

        void wire(RemoteUserRegistryAdapter keycloak) {
            Mockito.when(keycloak.createProvisionedUser(any(Tenant.class), any(User.class), anyBoolean())).thenAnswer(i -> {
                User user = i.getArgument(1);
                if (this.accounts.values().stream().anyMatch(a -> a.getUsername().equalsIgnoreCase(user.getUsername()))) {
                    return Mono.error(new ConflictException(StandardErrorCodes.USER_CREATION_FAILED.getError(user.getUsername())));
                }
                String id = "kc-" + UUID.randomUUID();
                user.setRemoteUserId(id);
                User copy = new User();
                copy.setUsername(user.getUsername());
                copy.setEmail(user.getEmail());
                copy.setFirstname(user.getFirstname());
                copy.setLastname(user.getLastname());
                copy.setPassword(user.getPassword());
                this.accounts.put(id, copy);
                this.enabled.put(id, i.getArgument(2));
                this.created.add(id);
                return Mono.just(user);
            });
            Mockito.when(keycloak.findUserByUsernameOrEmail(any(Tenant.class), anyString(), any())).thenAnswer(i -> {
                String username = i.getArgument(1);
                String email = i.getArgument(2);
                return Mono.justOrEmpty(this.accounts.entrySet().stream()
                        .filter(e -> username.equalsIgnoreCase(e.getValue().getUsername()) || (email != null && email.equalsIgnoreCase(e.getValue().getEmail())))
                        .findFirst()
                        .map(e -> {
                            User user = new User();
                            user.setRemoteUserId(e.getKey());
                            user.setUsername(e.getValue().getUsername());
                            user.setEmail(e.getValue().getEmail());
                            user.setOrigin("sso");
                            user.setMetadata(new graal.systems.core.Metadata());
                            return user;
                        }));
            });
            Mockito.when(keycloak.setEnabled(any(Tenant.class), anyString(), anyBoolean())).thenAnswer(i -> {
                this.enabled.put(i.getArgument(1), i.getArgument(2));
                return Mono.empty();
            });
            Mockito.when(keycloak.findFederatedIdentities(any(Tenant.class), anyString())).thenAnswer(i ->
                    Flux.fromIterable(this.links.getOrDefault(i.<String>getArgument(1), List.of())));
            Mockito.when(keycloak.linkFederatedIdentity(any(Tenant.class), anyString(), any(FederatedIdentityLink.class))).thenAnswer(i -> {
                String account = i.getArgument(1);
                FederatedIdentityLink link = i.getArgument(2);
                boolean elsewhere = this.links.entrySet().stream().anyMatch(e -> !e.getKey().equals(account) && e.getValue().stream()
                        .anyMatch(l -> l.identityProvider().equals(link.identityProvider()) && l.userId().equalsIgnoreCase(link.userId())));
                if (elsewhere) {
                    return Mono.error(new ConflictException(StandardErrorCodes.FEDERATED_IDENTITY_TAKEN.getError(link.userId(), link.identityProvider())));
                }
                this.links.computeIfAbsent(account, k -> new CopyOnWriteArrayList<>()).add(link);
                return Mono.empty();
            });
            Mockito.when(keycloak.deleteUser(any(Tenant.class), any(User.class))).thenAnswer(i -> {
                User user = i.getArgument(1);
                this.accounts.remove(user.getRemoteUserId());
                this.links.remove(user.getRemoteUserId());
                return Mono.empty();
            });
            Mockito.when(keycloak.updateUser(any(Tenant.class), any(User.class))).thenAnswer(i -> {
                User user = i.getArgument(1);
                User account = this.accounts.get(user.getRemoteUserId());
                if (account != null) {
                    account.setFirstname(user.getFirstname());
                    account.setLastname(user.getLastname());
                    account.setEmail(user.getEmail());
                }
                return Mono.just(user);
            });
        }
    }
}
