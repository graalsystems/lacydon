package graal.systems.system;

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
import graal.systems.system.adapter.ManagedKdcSchedulerAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;

/**
 * ADR 0114, lot K2, resources PR (2026-11-25), in the REAL graal-api (security chain, RBAC, database, contract):
 * {@code /kerberos/realms}. Only the managed KDC scheduler is mocked (KDC address). Proves: 403 BEFORE reading
 * the body; life cycle; rules (AES only, durations, KDC never in the cluster, name never GRAAL); two tenants,
 * same name, cross access → 404; read-only projection of the managed KDC; cross uniqueness in both directions
 * (declared realm named like the managed KDC, managed KDC named like a declared realm); 409 in use; read by a
 * project's editor.
 */
class KerberosRealmContextTest extends FullContextTest {

    static final String A = FullContext.TENANT_A;
    static final String B = FullContext.TENANT_B;
    static final MediaType REALM = MediaType.parseMediaType("application/vnd.graal.systems.v1.kerberos-realm+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");
    static final String EDITOR = "c7k2-user-e";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @MockitoBean
    ManagedKdcSchedulerAdapter scheduler;

    private String project;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        clean();
        this.project = "c7k2-project-" + UUID.randomUUID();
        FullContext.sql(
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('" + this.project + "', '" + A + "', 'Project K2', 'k2', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-a')",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('" + EDITOR + "', '" + A + "', 'sub-k2e', 'edith', '***************', 'edith@graal.test', false, now(), now()) on conflict do nothing",
                // Project Contributor of the test's project: /project/edit on IT, nothing on the tenant.
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('c7k2-ra-e', '" + A + "', '0000-0000-0000-0005', '" + EDITOR + "', 'user', '" + this.project + "', 'project', now(), now()) "
                        + "on conflict (id) do update set resource_id = excluded.resource_id");
        Mockito.when(this.scheduler.unavailable()).thenReturn(null);
        Mockito.when(this.scheduler.locate(any(), any())).thenAnswer(inv -> {
            ManagedKdc kdc = inv.getArgument(1);
            kdc.setHost("kdc-k2.tenant-a.svc.cluster.local");
            return Mono.just(kdc);
        });
    }

    @AfterEach
    void clean() {
        FullContext.sql(
                "delete from s_system.kerberos_identity where tenant_id in ('" + A + "', '" + B + "')",
                "delete from s_system.kerberos_realm where tenant_id in ('" + A + "', '" + B + "')",
                "delete from s_system.kerberos_kdc where tenant_id = '" + A + "'",
                "delete from s_iam.role_assignment where id = 'c7k2-ra-e'");
    }

    private EntityExchangeResult<String> call(HttpMethod method, String path, String subject, String tenant, MediaType type, String body) {
        String realm = A.equals(tenant) ? FullContext.REALM_A : FullContext.REALM_B;
        var spec = this.client.method(method).uri("/api/v1" + path)
                .header("Authorization", "Bearer " + FullContext.userToken(realm, subject)).header("X-Tenant", tenant)
                .accept(MediaType.ALL);
        return (body == null ? spec : spec.contentType(type).bodyValue(body)).exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> alice(HttpMethod method, String path, String body) {
        return call(method, path, "sub-a", A, HttpMethod.PATCH.equals(method) ? PATCH : REALM, body);
    }

    private static void status(EntityExchangeResult<String> r, int expected, String code) {
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(expected);
        if (code != null) {
            assertThat(r.getResponseBody()).contains(code);
        }
    }

    private static JsonNode json(EntityExchangeResult<String> r) {
        return JSON.readTree(r.getResponseBody());
    }

    private static final String AD = "{\"name\":\"AD.ACME.FR\",\"kdcs\":[\"DC1.ad.acme.fr\",\"dc2.ad.acme.fr:88\"],"
            + "\"enctypes\":[\"aes256-cts-hmac-sha1-96\"],\"domain_realm\":[\".ad.acme.fr\",\"nn.lac.acme.fr\"],"
            + "\"capaths\":{\"C7-K2.GRAAL\":\".\"},\"ticket_lifetime\":3600,\"renew_lifetime\":86400,\"description\":\"l'AD\"}";

    private String create(String subject, String tenant, String body) {
        EntityExchangeResult<String> r = call(HttpMethod.POST, "/kerberos/realms", subject, tenant, REALM, body);
        status(r, 201, null);
        return json(r).get("id").asString();
    }

    @Test
    @DisplayName("without the permission (carole): 403 on the five operations, BEFORE the body is read, whether the resource exists or not")
    void theRightComesBeforeTheBody() {
        String id = create("sub-a", A, AD);
        for (String target : new String[]{id, "r-unknown"}) {
            status(call(HttpMethod.GET, "/kerberos/realms/" + target, "sub-c", A, REALM, null), 403, "UNAUTHORIZED");
            status(call(HttpMethod.PATCH, "/kerberos/realms/" + target, "sub-c", A, PATCH, "[{\"op\":\"replace\",\"path\":\"/name\",\"value\":[1]}]"), 403, "UNAUTHORIZED");
            status(call(HttpMethod.DELETE, "/kerberos/realms/" + target, "sub-c", A, REALM, null), 403, "UNAUTHORIZED");
        }
        status(call(HttpMethod.GET, "/kerberos/realms", "sub-c", A, REALM, null), 403, "UNAUTHORIZED");
        status(call(HttpMethod.POST, "/kerberos/realms", "sub-c", A, REALM, "{\"name\":[\"x\"],\"kdcs\":7}"), 403, "UNAUTHORIZED");
        status(call(HttpMethod.POST, "/kerberos/realms", "sub-c", A, REALM, "{}"), 403, "UNAUTHORIZED");
        assertThat(FullContext.queryString("select count(*) from s_system.kerberos_realm where tenant_id = '" + A + "'")).isEqualTo("1");
    }

    @Test
    @DisplayName("lifecycle: create (201 + Location, normalized), list, read, PATCH (KDC, description), immutable name, delete (204), read again (404)")
    void lifecycle() {
        EntityExchangeResult<String> created = alice(HttpMethod.POST, "/kerberos/realms", AD);
        status(created, 201, null);
        JsonNode body = json(created);
        String id = body.get("id").asString();
        assertThat(created.getResponseHeaders().getLocation()).hasToString(created.getUrl() + "/" + id);
        assertThat(body.get("name").asString()).isEqualTo("AD.ACME.FR");
        assertThat(body.get("kdcs").toString()).isEqualTo("[\"dc1.ad.acme.fr\",\"dc2.ad.acme.fr:88\"]");
        assertThat(body.get("domain_realm").toString()).isEqualTo("[\".ad.acme.fr\",\"nn.lac.acme.fr\"]");
        assertThat(body.get("capaths").toString()).isEqualTo("{\"C7-K2.GRAAL\":\".\"}");
        assertThat(body.get("ticket_lifetime").asInt()).isEqualTo(3600);
        assertThat(body.get("owner").asString()).isEqualTo("c7-user-a");
        assertThat(body.has("managed")).as("NON_EMPTY: absent from a declared realm").isFalse();

        EntityExchangeResult<String> list = alice(HttpMethod.GET, "/kerberos/realms", null);
        status(list, 200, null);
        assertThat(list.getResponseHeaders().getContentType().toString()).startsWith("application/vnd.graal.systems.v1.kerberos-realm+json");
        assertThat(json(list)).hasSize(1);
        status(alice(HttpMethod.GET, "/kerberos/realms/" + id, null), 200, "AD.ACME.FR");

        EntityExchangeResult<String> patched = alice(HttpMethod.PATCH, "/kerberos/realms/" + id,
                "[{\"op\":\"replace\",\"path\":\"/kdcs\",\"value\":[\"dc3.ad.acme.fr\"]},{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"new\"},"
                        + "{\"op\":\"remove\",\"path\":\"/capaths\"}]");
        status(patched, 200, null);
        assertThat(json(patched).get("kdcs").toString()).isEqualTo("[\"dc3.ad.acme.fr\"]");
        assertThat(json(patched).has("capaths")).isFalse();
        assertThat(FullContext.queryString("select kdcs || '|' || description || '|' || coalesce(capaths, '-') from s_system.kerberos_realm where id = '" + id + "'"))
                .isEqualTo("dc3.ad.acme.fr|new|-");
        status(alice(HttpMethod.PATCH, "/kerberos/realms/" + id, "[{\"op\":\"replace\",\"path\":\"/name\",\"value\":\"OTHER.FR\"}]"), 400, "KERBEROS_REALM_INVALID");
        status(alice(HttpMethod.PATCH, "/kerberos/realms/" + id, "[{\"op\":\"replace\",\"path\":\"/enctypes\",\"value\":[\"arcfour-hmac\"]}]"), 400, "KERBEROS_REALM_INVALID");

        status(alice(HttpMethod.DELETE, "/kerberos/realms/" + id, null), 204, null);
        status(alice(HttpMethod.GET, "/kerberos/realms/" + id, null), 404, "KERBEROS_REALM_NOT_FOUND");
        status(alice(HttpMethod.DELETE, "/kerberos/realms/" + id, null), 404, "KERBEROS_REALM_NOT_FOUND");
        status(alice(HttpMethod.PATCH, "/kerberos/realms/" + id, "[]"), 404, "KERBEROS_REALM_NOT_FOUND");
    }

    @Test
    @DisplayName("rules: AES only (RC4, DES → 400), lifetimes ≥ 300 s, KDC never of the cluster nor loopback, name never GRAAL, unknown field, duplicate → 409")
    void rules() {
        String[] invalid = {
                "{\"name\":\"AD.ACME.FR\",\"kdcs\":[\"dc1.acme.fr\"],\"enctypes\":[\"rc4-hmac\"]}",
                "{\"name\":\"AD.ACME.FR\",\"kdcs\":[\"dc1.acme.fr\"],\"enctypes\":[\"des-cbc-md5\"]}",
                "{\"name\":\"AD.ACME.FR\",\"kdcs\":[\"dc1.acme.fr\"],\"ticket_lifetime\":120}",
                "{\"name\":\"AD.ACME.FR\",\"kdcs\":[\"dc1.acme.fr\"],\"renew_lifetime\":600.5}",
                "{\"name\":\"AD.ACME.FR\",\"kdcs\":[\"localhost\"]}",
                "{\"name\":\"AD.ACME.FR\",\"kdcs\":[\"127.0.0.1:88\"]}",
                "{\"name\":\"AD.ACME.FR\",\"kdcs\":[\"169.254.169.254\"]}",
                // Security review of #941, no. 2: addresses disguised as a name (glibc: 127.0.0.1, 169.254.169.254).
                "{\"name\":\"AD.ACME.FR\",\"kdcs\":[\"0x7f.1\"]}",
                "{\"name\":\"AD.ACME.FR\",\"kdcs\":[\"0x7f000001:88\"]}",
                "{\"name\":\"AD.ACME.FR\",\"kdcs\":[\"0xa9.0xfe.0xa9.0xfe\"]}",
                "{\"name\":\"AD.ACME.FR\",\"kdcs\":[\"2130706433\"]}",
                "{\"name\":\"AD.ACME.FR\",\"kdcs\":[\"kdc.graal.svc.cluster.local\"]}",
                "{\"name\":\"AD.ACME.FR\",\"kdcs\":[\"kdc.graal.svc\"]}",
                "{\"name\":\"AD.ACME.FR\",\"kdcs\":[\"dc1.acme.fr:0\"]}",
                "{\"name\":\"AD.ACME.FR\",\"kdcs\":[]}",
                "{\"name\":\"AD.ACME.FR\",\"kdcs\":[\"a.fr\",\"b.fr\",\"c.fr\",\"d.fr\",\"e.fr\",\"f.fr\"]}",
                "{\"name\":\"ad.acme.fr\",\"kdcs\":[\"dc1.acme.fr\"]}",
                "{\"name\":\"C7.GRAAL\",\"kdcs\":[\"dc1.acme.fr\"]}",
                "{\"name\":\"GRAAL\",\"kdcs\":[\"dc1.acme.fr\"]}",
                "{\"name\":\"AD.ACME.FR\",\"kdcs\":[\"dc1.acme.fr\"],\"domain_realm\":[\"..acme.fr\"]}",
                "{\"name\":\"AD.ACME.FR\",\"kdcs\":[\"dc1.acme.fr\"],\"capaths\":{\"ad.acme.fr\":\".\"}}",
                "{\"name\":\"AD.ACME.FR\",\"kdcs\":[\"dc1.acme.fr\"],\"unknown\":1}",
        };
        for (String body : invalid) {
            EntityExchangeResult<String> r = alice(HttpMethod.POST, "/kerberos/realms", body);
            assertThat(r.getStatus().value()).as(body + " → " + r.getResponseBody()).isEqualTo(400);
            assertThat(r.getResponseBody()).as(body).contains("KERBEROS_REALM_INVALID");
        }
        status(alice(HttpMethod.POST, "/kerberos/realms", ""), 400, null);
        assertThat(FullContext.queryString("select count(*) from s_system.kerberos_realm where tenant_id = '" + A + "'")).as("nothing written").isEqualTo("0");

        create("sub-a", A, "{\"name\":\"AD.ACME.FR\",\"kdcs\":[\"10.0.0.5\"]}");
        status(alice(HttpMethod.POST, "/kerberos/realms", "{\"name\":\"AD.ACME.FR\",\"kdcs\":[\"dc1.acme.fr\"]}"), 409, "KERBEROS_REALM_ALREADY_EXISTS");
    }

    @Test
    @DisplayName("two tenants declare the SAME realm, each its own KDCs; cross access returns 404, like an unknown id")
    void twoTenantsSameRealm() {
        String a = create("sub-a", A, "{\"name\":\"AD.ACME.FR\",\"kdcs\":[\"dc.a.acme.fr\"]}");
        String b = create("sub-b", B, "{\"name\":\"AD.ACME.FR\",\"kdcs\":[\"dc.b.acme.fr\"]}");
        assertThat(a).isNotEqualTo(b);
        status(alice(HttpMethod.GET, "/kerberos/realms/" + b, null), 404, "KERBEROS_REALM_NOT_FOUND");
        status(alice(HttpMethod.PATCH, "/kerberos/realms/" + b, "[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"x\"}]"), 404, "KERBEROS_REALM_NOT_FOUND");
        status(alice(HttpMethod.DELETE, "/kerberos/realms/" + b, null), 404, "KERBEROS_REALM_NOT_FOUND");
        EntityExchangeResult<String> list = alice(HttpMethod.GET, "/kerberos/realms", null);
        assertThat(json(list)).hasSize(1);
        assertThat(list.getResponseBody()).contains("dc.a.acme.fr").doesNotContain("dc.b.acme.fr");
        assertThat(FullContext.queryString("select kdcs from s_system.kerberos_realm where id = '" + b + "'")).isEqualTo("dc.b.acme.fr");
    }

    @Test
    @DisplayName("managed KDC: its realm is PROJECTED (managed, id of the KDC, read-only: PATCH and DELETE → 400); cross uniqueness in both directions (409)")
    void managedProjectionAndCrossUniqueness() {
        String kdc = "kdc-k2-" + UUID.randomUUID().toString().substring(0, 8);
        FullContext.sql("insert into s_system.kerberos_kdc(id, tenant_id, infrastructure_id, realm, root_secret_id, sso_users, proxy_id, created, updated) values ('"
                + kdc + "', '" + A + "', 'infra-k2', 'K2-MANAGED.TEST', 'kdc-root-k2', false, '2b2c3d4e5f60718293a4b5c6d7e8f90a', now(), now())");
        String declared = create("sub-a", A, AD);

        EntityExchangeResult<String> list = alice(HttpMethod.GET, "/kerberos/realms", null);
        status(list, 200, null);
        JsonNode all = json(list);
        assertThat(all).hasSize(2);
        JsonNode managed = all.get(1);
        assertThat(managed.get("id").asString()).isEqualTo(kdc);
        assertThat(managed.get("name").asString()).isEqualTo("K2-MANAGED.TEST");
        assertThat(managed.get("managed").asBoolean()).isTrue();
        assertThat(managed.get("kdcs").toString()).isEqualTo("[\"kdc-k2.tenant-a.svc.cluster.local:88\"]");
        status(alice(HttpMethod.GET, "/kerberos/realms/" + kdc, null), 200, "\"managed\":true");
        status(alice(HttpMethod.PATCH, "/kerberos/realms/" + kdc, "[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"x\"}]"), 400, "KERBEROS_REALM_INVALID");
        status(alice(HttpMethod.DELETE, "/kerberos/realms/" + kdc, null), 400, "KERBEROS_REALM_INVALID");
        assertThat(FullContext.queryString("select count(*) from s_system.kerberos_kdc where id = '" + kdc + "'")).isEqualTo("1");

        // a declared realm named like the managed KDC
        status(alice(HttpMethod.POST, "/kerberos/realms", "{\"name\":\"K2-MANAGED.TEST\",\"kdcs\":[\"dc1.acme.fr\"]}"), 409, "KERBEROS_REALM_ALREADY_EXISTS");
        // the managed KDC named like a declared realm (the existing KDC removed first: only one per tenant)
        FullContext.sql("delete from s_system.kerberos_kdc where id = '" + kdc + "'");
        EntityExchangeResult<String> kdcCreated = call(HttpMethod.POST, "/kerberos/kdc", "sub-a", A, MediaType.APPLICATION_JSON,
                "{\"infrastructure_id\":\"infra-k2\",\"realm\":\"AD.ACME.FR\"}");
        status(kdcCreated, 409, "KERBEROS_REALM_ALREADY_EXISTS");
        Mockito.verify(this.scheduler, Mockito.never()).prepare(any(), any());
        assertThat(declared).isNotBlank();

        // Dev proof of K2 (#949): a managed KDC with the default realm `<TENANT>.GRAAL` — a declared realm with its name
        // is the announced conflict (409), not the refusal of reserved names (400); another *.GRAAL remains 400.
        FullContext.sql("insert into s_system.kerberos_kdc(id, tenant_id, infrastructure_id, realm, root_secret_id, sso_users, proxy_id, created, updated) values ('"
                + kdc + "', '" + A + "', 'infra-k2', 'C7-K2.GRAAL', 'kdc-root-k2', false, '3b2c3d4e5f60718293a4b5c6d7e8f90a', now(), now())");
        status(alice(HttpMethod.POST, "/kerberos/realms", "{\"name\":\"C7-K2.GRAAL\",\"kdcs\":[\"dc1.acme.fr\"]}"), 409, "KERBEROS_REALM_ALREADY_EXISTS");
        status(alice(HttpMethod.POST, "/kerberos/realms", "{\"name\":\"OTHER.GRAAL\",\"kdcs\":[\"dc1.acme.fr\"]}"), 400, "KERBEROS_REALM_INVALID");
    }

    /**
     * Security review of K2/K4 (2026-11-25, minor 5): moving a realm's KDCs means choosing to whom the runs of its
     * identities present a PA-ENC-TIMESTAMP crackable offline. A custom role that carries {@code /tenant/admin}
     * WITHOUT {@code /secret/read} (the catalog's Tenant Administrator, {@code /*}, reads everything) no longer moves
     * the KDCs of a realm that has a {@code password} or {@code keytab} identity; it can still change its
     * description.
     */
    @Test
    @DisplayName("K2/K4 review: /tenant/admin without /secret/read on the password of an identity of the realm → its kdcs do not move (403); description and order yes; Tenant Administrator yes")
    void movingTheKdcsOfARealmRequiresReadingItsIdentitiesKeys() {
        String id = create("sub-a", A, AD);
        FullContext.sql("insert into s_system.kerberos_identity(id, tenant_id, project_id, name, principal, realm_id, source, secret_id, created, updated) values "
                        + "('ki-k2m5-" + UUID.randomUUID() + "', '" + A + "', '" + this.project + "', 'svc-pw', 'svc-pw@AD.ACME.FR', '" + id + "', 'password', 'k2m5-pw', now(), now())",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('k2m5-user-t', '" + A + "', 'sub-k2m5', 'tom', '***************', 'tom@graal.test', false, now(), now()) on conflict do nothing",
                "insert into s_iam.role(id, type, name, description, created, updated, metadata) values "
                        + "('k2m5-role-t', 'internal', 'Admin without secrets', 'test', now(), now(), '{}') on conflict do nothing",
                "insert into s_iam.permission(id, role_id, permission) values ('k2m5-perm-t', 'k2m5-role-t', '/tenant/admin') on conflict do nothing",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('k2m5-ra-t', '" + A + "', 'k2m5-role-t', 'k2m5-user-t', 'user', '" + A + "', 'tenant', now(), now()) on conflict do nothing");
        try {
            String move = "[{\"op\":\"replace\",\"path\":\"/kdcs\",\"value\":[\"kdc.attacker.example\"]}]";
            status(call(HttpMethod.PATCH, "/kerberos/realms/" + id, "sub-k2m5", A, PATCH, move), 403, "UNAUTHORIZED");
            assertThat(FullContext.queryString("select kdcs from s_system.kerberos_realm where id = '" + id + "'"))
                    .as("nothing is written").doesNotContain("attacker");
            // The other fields, and the same set of KDCs in another order: allowed.
            status(call(HttpMethod.PATCH, "/kerberos/realms/" + id, "sub-k2m5", A, PATCH,
                    "[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"x\"},"
                            + "{\"op\":\"replace\",\"path\":\"/kdcs\",\"value\":[\"dc2.ad.acme.fr:88\",\"dc1.ad.acme.fr\"]}]"), 200, null);
            // The catalog's Tenant Administrator (/*) reads the secret: they move the KDCs.
            status(alice(HttpMethod.PATCH, "/kerberos/realms/" + id, "[{\"op\":\"replace\",\"path\":\"/kdcs\",\"value\":[\"dc3.ad.acme.fr\"]}]"), 200, null);
            assertThat(FullContext.queryString("select kdcs from s_system.kerberos_realm where id = '" + id + "'")).contains("dc3.ad.acme.fr");
        } finally {
            FullContext.sql("delete from s_iam.role_assignment where id = 'k2m5-ra-t'",
                    "delete from s_iam.permission where id = 'k2m5-perm-t'",
                    "delete from s_iam.role where id = 'k2m5-role-t'",
                    "delete from s_iam.\"user\" where id = 'k2m5-user-t'");
        }
    }

    @Test
    @DisplayName("an identity designates the realm: DELETE → 409 KERBEROS_REALM_IN_USE, nothing is removed")
    void inUse() {
        String id = create("sub-a", A, AD);
        FullContext.sql("insert into s_system.kerberos_identity(id, tenant_id, project_id, name, principal, realm_id, source, secret_id, created, updated) values "
                + "('ki-k2-" + UUID.randomUUID() + "', '" + A + "', '" + this.project + "', 'svc', 'svc@AD.ACME.FR', '" + id + "', 'keytab', 'kt', now(), now())");
        status(alice(HttpMethod.DELETE, "/kerberos/realms/" + id, null), 409, "KERBEROS_REALM_IN_USE");
        assertThat(FullContext.queryString("select count(*) from s_system.kerberos_realm where id = '" + id + "'")).isEqualTo("1");
    }

    @Test
    @DisplayName("the editor of ONE project reads the realms (they choose that of their identity), without writing them (403)")
    void aProjectEditorReadsTheRealms() {
        String id = create("sub-a", A, AD);
        status(call(HttpMethod.GET, "/kerberos/realms", "sub-k2e", A, REALM, null), 200, "AD.ACME.FR");
        status(call(HttpMethod.GET, "/kerberos/realms/" + id, "sub-k2e", A, REALM, null), 200, "AD.ACME.FR");
        status(call(HttpMethod.POST, "/kerberos/realms", "sub-k2e", A, REALM, "{\"name\":\"OTHER.FR\",\"kdcs\":[\"dc.other.fr\"]}"), 403, "UNAUTHORIZED");
        status(call(HttpMethod.DELETE, "/kerberos/realms/" + id, "sub-k2e", A, REALM, null), 403, "UNAUTHORIZED");
    }

    private static KerberosRealm declared(String name) {
        KerberosRealm r = new KerberosRealm();
        r.setId(UUID.randomUUID().toString());
        r.setTenantId(A);
        r.setName(name);
        r.setKdcs(java.util.List.of("dc1.acme.fr"));
        r.setCreated(java.time.Instant.now());
        r.setUpdated(r.getCreated());
        return r;
    }

    private static ManagedKdc kdcNamed(String realm) {
        ManagedKdc k = new ManagedKdc();
        k.setId("kdc-lock-" + UUID.randomUUID().toString().substring(0, 8));
        k.setTenantId(A);
        k.setInfrastructureId("infra-k2");
        k.setRealm(realm);
        k.setRootSecretId("kdc-root-lock");
        k.setProxyId(UUID.randomUUID().toString().replace("-", ""));
        k.setCreated(java.time.Instant.now());
        k.setUpdated(k.getCreated());
        return k;
    }

    /**
     * ADR 0114, K2 (PR 3) — gap no. 1 of #941: the CROSS uniqueness declared realm / managed KDC realm held by the
     * DATABASE, under the lock on the tenant's realm names ({@code pg_advisory_xact_lock}), not only by the
     * managers' check: the repositories ALONE refuse in both directions, and SIMULTANEOUS creations on both sides
     * never leave two rows with the same name.
     */
    @Test
    @DisplayName("cross uniqueness under lock: each repository refuses the name of the other table; 12 simultaneous realm/KDC races → a single row every time")
    void crossUniquenessIsHeldUnderTheLock() {
        graal.systems.system.adapter.KerberosIdentityRepositoryAdapter realms = this.context.getBean(graal.systems.system.adapter.KerberosIdentityRepositoryAdapter.class);
        graal.systems.system.adapter.ManagedKdcRepositoryAdapter kdcs = this.context.getBean(graal.systems.system.adapter.ManagedKdcRepositoryAdapter.class);
        ManagedKdc kdc = kdcs.createKdc(kdcNamed("LOCK.TEST")).block(java.time.Duration.ofSeconds(10));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> realms.createRealm(declared("LOCK.TEST")).block(java.time.Duration.ofSeconds(10)))
                .isInstanceOf(graal.systems.system.adapter.KerberosIdentityRepositoryAdapter.RealmNameTaken.class);
        assertThat(FullContext.queryString("select count(*) from s_system.kerberos_realm where tenant_id = '" + A + "'")).isEqualTo("0");
        FullContext.sql("delete from s_system.kerberos_kdc where id = '" + kdc.getId() + "'");

        realms.createRealm(declared("DECLARE.TEST")).block(java.time.Duration.ofSeconds(10));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> kdcs.createKdc(kdcNamed("DECLARE.TEST")).block(java.time.Duration.ofSeconds(10)))
                .isInstanceOf(graal.systems.system.adapter.KerberosIdentityRepositoryAdapter.RealmNameTaken.class);
        assertThat(FullContext.queryString("select count(*) from s_system.kerberos_kdc where tenant_id = '" + A + "'")).isEqualTo("0");

        for (int i = 0; i < 12; i++) {
            String name = "COURSE" + i + ".TEST";
            reactor.core.publisher.Mono<String> realm = realms.createRealm(declared(name)).map(r -> "realm")
                    .onErrorResume(e -> reactor.core.publisher.Mono.just("refusal")).subscribeOn(reactor.core.scheduler.Schedulers.parallel());
            reactor.core.publisher.Mono<String> managed = kdcs.createKdc(kdcNamed(name)).map(k -> "kdc")
                    .onErrorResume(e -> reactor.core.publisher.Mono.just("refusal")).subscribeOn(reactor.core.scheduler.Schedulers.parallel());
            reactor.util.function.Tuple2<String, String> both = reactor.core.publisher.Mono.zip(realm, managed).block(java.time.Duration.ofSeconds(20));
            long rows = Long.parseLong(FullContext.queryString("select (select count(*) from s_system.kerberos_realm where tenant_id = '" + A
                    + "' and name = '" + name + "') + (select count(*) from s_system.kerberos_kdc where tenant_id = '" + A + "' and realm = '" + name + "')"));
            assertThat(rows).as(name + " " + both).isEqualTo(1);
            FullContext.sql("delete from s_system.kerberos_kdc where tenant_id = '" + A + "'",
                    "delete from s_system.kerberos_realm where tenant_id = '" + A + "' and name = '" + name + "'");
        }
    }
}
