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

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

import static graal.systems.system.TestKeytabs.AES128;
import static graal.systems.system.TestKeytabs.AES256;
import static graal.systems.system.TestKeytabs.RC4;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;

/**
 * ADR 0114, lot K2, PR des ressources (2026-11-25), dans le VRAI graal-api : {@code /projects/{projectId}/kerberos-identities}
 * et {@code kerberos_identity_id} d'une connexion. Prouve : 403 AVANT la lecture du corps ; keytab LUE à l'écriture (kvno et
 * types observés ; sans clé du principal, RC4 seul, mauvais realm → 400 ; jamais rendue) ; mot de passe (labels) ; K3 (Secret du
 * cluster du client : /infrastructure/edit, lieu, jamais lu) ; identité gérée (sans KDC → 400 ; principal run/&lt;projet&gt;) ; doublon → 409 ; accès croisé → 404 ; une
 * connexion la désigne (exclusivités, même projet), ce qui la rend indélébile (409) ; graal-api n'agit pas sous elle (501) ;
 * la suppression du projet la purge.
 */
class KerberosIdentityContextTest extends FullContextTest {

    static final String A = FullContext.TENANT_A;
    static final String B = FullContext.TENANT_B;
    static final MediaType IDENTITY = MediaType.parseMediaType("application/vnd.graal.systems.v1.kerberos-identity+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");
    static final String PRINCIPAL = "svc-graal@AD.ACME.FR";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @MockitoBean
    ManagedKdcSchedulerAdapter scheduler;

    private String project;
    private String other;
    private String realm;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        clean();
        this.project = "c7k2i-projet-" + UUID.randomUUID();
        this.other = "c7k2i-autre-" + UUID.randomUUID();
        this.realm = "c7k2i-realm-" + UUID.randomUUID();
        FullContext.sql(
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('" + this.project + "', '" + A + "', 'Projet K2', 'k2', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-a'), "
                        + "('" + this.other + "', '" + A + "', 'Autre projet K2', 'k2', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-a')",
                "insert into s_system.kerberos_realm(id, tenant_id, name, kdcs, created, updated) values ('" + this.realm + "', '" + A
                        + "', 'AD.ACME.FR', 'dc1.ad.acme.fr', now(), now())");
        Mockito.when(this.scheduler.unavailable()).thenReturn(null);
        Mockito.when(this.scheduler.locate(any(), any())).thenAnswer(inv -> Mono.just(inv.getArgument(1)));
    }

    @AfterEach
    void clean() {
        FullContext.sql(
                "update s_system.data_connection set kerberos_identity_id = null where tenant_id in ('" + A + "', '" + B + "')",
                "delete from s_system.data_connection where project_id like 'c7k2i-%'",
                "delete from s_system.kerberos_identity where tenant_id in ('" + A + "', '" + B + "')",
                "delete from s_system.kerberos_realm where tenant_id in ('" + A + "', '" + B + "')",
                "delete from s_system.kerberos_kdc where tenant_id = '" + A + "'");
    }

    private EntityExchangeResult<String> call(HttpMethod method, String path, String subject, String tenant, MediaType type, String body) {
        String keycloakRealm = A.equals(tenant) ? FullContext.REALM_A : FullContext.REALM_B;
        var spec = this.client.method(method).uri("/api/v1" + path)
                .header("Authorization", "Bearer " + FullContext.userToken(keycloakRealm, subject)).header("X-Tenant", tenant)
                .accept(MediaType.ALL);
        return (body == null ? spec : spec.contentType(type).bodyValue(body)).exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> alice(HttpMethod method, String path, String body) {
        return call(method, path, "sub-a", A, HttpMethod.PATCH.equals(method) ? PATCH : IDENTITY, body);
    }

    private String identities() {
        return "/projects/" + this.project + "/kerberos-identities";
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

    /** A secret created BY THE API (sealed by the vault), with the labels given. */
    private String secret(String base64, String labels) {
        EntityExchangeResult<String> r = call(HttpMethod.POST, "/secrets", "sub-a", A,
                MediaType.parseMediaType("application/vnd.graal.systems.v1.secret+json"),
                "{\"name\":\"k2-" + UUID.randomUUID() + "\",\"data\":\"" + base64 + "\",\"labels\":{" + labels + "}}");
        status(r, 201, null);
        return json(r).get("id").asString();
    }

    private String labels(String project, String kind, String realm) {
        return "\"graal.systems/project\":\"" + project + "\",\"graal.systems/kerberos-" + kind + "\":\"true\",\"graal.systems/kerberos-realm\":\"" + realm + "\"";
    }

    private String keytabSecret(TestKeytabs.Key... keys) {
        return secret(TestKeytabs.base64(keys), labels(this.project, "keytab", "AD.ACME.FR"));
    }

    private String identityBody(String name, String source, String principal, String secretId) {
        return "{\"name\":\"" + name + "\",\"source\":\"" + source + "\",\"principal\":\"" + principal + "\",\"realm_id\":\"" + this.realm
                + "\",\"secret_id\":\"" + secretId + "\"}";
    }

    @Test
    @DisplayName("sans droit (carole) : 403 sur les cinq opérations, AVANT la lecture du corps, identité existante ou non")
    void theRightComesBeforeTheBody() {
        String keytab = keytabSecret(new TestKeytabs.Key(PRINCIPAL, 2, AES256));
        String id = json(alice(HttpMethod.POST, identities(), identityBody("svc", "keytab", PRINCIPAL, keytab))).get("id").asString();
        for (String target : new String[]{id, "i-inconnue"}) {
            status(call(HttpMethod.GET, identities() + "/" + target, "sub-c", A, IDENTITY, null), 403, "UNAUTHORIZED");
            status(call(HttpMethod.PATCH, identities() + "/" + target, "sub-c", A, PATCH, "[{\"op\":\"replace\",\"path\":\"/name\",\"value\":[1]}]"), 403, "UNAUTHORIZED");
            status(call(HttpMethod.DELETE, identities() + "/" + target, "sub-c", A, IDENTITY, null), 403, "UNAUTHORIZED");
        }
        status(call(HttpMethod.GET, identities(), "sub-c", A, IDENTITY, null), 403, "UNAUTHORIZED");
        status(call(HttpMethod.POST, identities(), "sub-c", A, IDENTITY, "{\"name\":[\"x\"],\"source\":7}"), 403, "UNAUTHORIZED");
        status(call(HttpMethod.POST, identities(), "sub-c", A, IDENTITY, "{\"name\":\"x\",\"source\":\"cluster-secret\"}"), 403, "UNAUTHORIZED");
        assertThat(FullContext.queryString("select count(*) from s_system.kerberos_identity where project_id = '" + this.project + "'")).isEqualTo("1");
    }

    @Test
    @DisplayName("keytab : lue à l'écriture (kvno et types observés), jamais rendue ; liste, lecture, PATCH (nom), suppression")
    void keytabLifecycle() {
        String value = TestKeytabs.base64(new TestKeytabs.Key(PRINCIPAL, 4, RC4), new TestKeytabs.Key(PRINCIPAL, 5, AES128),
                new TestKeytabs.Key(PRINCIPAL, 5, AES256), new TestKeytabs.Key("autre@AD.ACME.FR", 9, AES256));
        String keytab = secret(value, labels(this.project, "keytab", "AD.ACME.FR"));
        EntityExchangeResult<String> created = alice(HttpMethod.POST, identities(), identityBody("svc", "keytab", PRINCIPAL, keytab));
        status(created, 201, null);
        JsonNode body = json(created);
        String id = body.get("id").asString();
        assertThat(created.getResponseHeaders().getLocation()).hasToString(created.getUrl() + "/" + id);
        assertThat(body.get("project_id").asString()).isEqualTo(this.project);
        assertThat(body.get("principal").asString()).isEqualTo(PRINCIPAL);
        assertThat(body.get("kvno").asInt()).isEqualTo(5);
        assertThat(body.get("enctypes_observed").toString()).isEqualTo("[\"aes256-cts-hmac-sha1-96\",\"aes128-cts-hmac-sha1-96\"]");
        assertThat(body.has("kvno_observed_at")).isTrue();
        assertThat(body.has("data")).as("aucune valeur de secret").isFalse();
        assertThat(created.getResponseBody()).doesNotContain(value.substring(value.length() - 40));

        EntityExchangeResult<String> list = alice(HttpMethod.GET, identities(), null);
        status(list, 200, null);
        assertThat(list.getResponseHeaders().getContentType().toString()).startsWith("application/vnd.graal.systems.v1.kerberos-identity+json");
        assertThat(json(list)).hasSize(1);
        status(alice(HttpMethod.GET, identities() + "/" + id, null), 200, PRINCIPAL);

        EntityExchangeResult<String> patched = alice(HttpMethod.PATCH, identities() + "/" + id,
                "[{\"op\":\"replace\",\"path\":\"/name\",\"value\":\"svc-lac\"},{\"op\":\"add\",\"path\":\"/expires_at\",\"value\":\"2027-01-31T00:00:00Z\"}]");
        status(patched, 200, null);
        assertThat(json(patched).get("name").asString()).isEqualTo("svc-lac");
        assertThat(json(patched).get("kvno").asInt()).as("keytab non relue : rien de ce qu'elle prouve n'a changé").isEqualTo(5);
        assertThat(json(patched).get("expires_at").asString()).isEqualTo("2027-01-31T00:00:00Z");

        status(alice(HttpMethod.DELETE, identities() + "/" + id, null), 204, null);
        status(alice(HttpMethod.GET, identities() + "/" + id, null), 404, "KERBEROS_IDENTITY_NOT_FOUND");
    }

    @Test
    @DisplayName("refus 400 nommés : keytab sans clé du principal, RC4 seul, pas une keytab, secret d'un autre projet, sans label de realm, mauvais type, principal d'un autre realm, realm inconnu ; rien d'écrit")
    void refusals() {
        String noKey = keytabSecret(new TestKeytabs.Key("autre@AD.ACME.FR", 1, AES256));
        String rc4 = keytabSecret(new TestKeytabs.Key(PRINCIPAL, 3, RC4));
        String notKeytab = secret(Base64.getEncoder().encodeToString("pas une keytab".getBytes(StandardCharsets.UTF_8)), labels(this.project, "keytab", "AD.ACME.FR"));
        String otherProject = secret(TestKeytabs.base64(new TestKeytabs.Key(PRINCIPAL, 1, AES256)), labels(this.other, "keytab", "AD.ACME.FR"));
        String otherRealm = secret(TestKeytabs.base64(new TestKeytabs.Key(PRINCIPAL, 1, AES256)), labels(this.project, "keytab", "AUTRE.FR"));
        String password = secret(Base64.getEncoder().encodeToString("mot-de-passe".getBytes(StandardCharsets.UTF_8)), labels(this.project, "password", "AD.ACME.FR"));
        String[][] cases = {
                {identityBody("a", "keytab", PRINCIPAL, noKey), "holds no key for the principal"},
                {identityBody("b", "keytab", PRINCIPAL, rc4), "RC4 or DES keys only"},
                {identityBody("c", "keytab", PRINCIPAL, notKeytab), "not a MIT keytab"},
                {identityBody("d", "keytab", PRINCIPAL, otherProject), "is not bound to the project"},
                {identityBody("e", "keytab", PRINCIPAL, otherRealm), "graal.systems/kerberos-realm=AD.ACME.FR"},
                {identityBody("f", "keytab", PRINCIPAL, password), "graal.systems/kerberos-keytab=true"},
                {identityBody("g", "password", PRINCIPAL, noKey), "graal.systems/kerberos-password=true"},
                {identityBody("h", "keytab", "svc-graal@AUTRE.FR", noKey), "principal must be in the realm of realm_id"},
                {identityBody("i", "keytab", PRINCIPAL, noKey).replace(this.realm, "realm-inconnu"), "realm_id is not a realm of the tenant"},
                {"{\"name\":\"j\",\"source\":\"keytab\",\"realm_id\":\"" + this.realm + "\",\"secret_id\":\"" + noKey + "\"}", "principal is required"},
                {"{\"name\":\"k\",\"source\":\"keytab\",\"principal\":\"" + PRINCIPAL + "\",\"realm_id\":\"" + this.realm + "\"}", "secret_id is required"},
                {"{\"name\":\"l\",\"source\":\"inconnue\"}", "source is required"},
                {"{\"name\":\"m\",\"source\":\"managed\",\"inconnu\":1}", "unknown field"},
                {"{\"name\":\"n\",\"source\":\"managed\"}", "the tenant has no managed Kerberos KDC"},
        };
        for (String[] c : cases) {
            EntityExchangeResult<String> r = alice(HttpMethod.POST, identities(), c[0]);
            assertThat(r.getStatus().value()).as(c[0] + " → " + r.getResponseBody()).isEqualTo(400);
            assertThat(r.getResponseBody()).as(c[0]).contains("KERBEROS_IDENTITY_INVALID").contains(c[1]);
        }
        assertThat(FullContext.queryString("select count(*) from s_system.kerberos_identity where project_id = '" + this.project + "'")).isEqualTo("0");
    }

    @Test
    @DisplayName("mot de passe (labels kerberos-password + realm) : 201 sans kvno ; doublon : 409")
    void password() {
        String password = secret(Base64.getEncoder().encodeToString("mot-de-passe".getBytes(StandardCharsets.UTF_8)), labels(this.project, "password", "AD.ACME.FR"));
        EntityExchangeResult<String> created = alice(HttpMethod.POST, identities(), identityBody("svc", "password", PRINCIPAL, password));
        status(created, 201, null);
        assertThat(json(created).has("kvno")).isFalse();
        assertThat(created.getResponseBody()).doesNotContain("mot-de-passe");
        status(alice(HttpMethod.POST, identities(), identityBody("svc", "password", PRINCIPAL, password)), 409, "KERBEROS_IDENTITY_ALREADY_EXISTS");
    }

    /** Une infrastructure Kubernetes (cible sans kubeconfig : rien n'est joint). */
    private static String infrastructure(String id, String tenant, String type, String namespace, boolean trusted) {
        return "('" + id + "', " + (tenant == null ? "null" : "'" + tenant + "'") + ", '" + type + "', 'eu-west-3', 'FR', '" + id + "', 'k3', "
                + "'{\"type\":\"kubernetes\",\"mode\":\"kubeconfig\"" + (namespace == null ? "" : ",\"namespace\":\"" + namespace + "\"") + "}', "
                + "'{}', now(), now(), '[]', '{}', false, " + trusted + ")";
    }

    private String clusterSecretBody(String name, String infrastructure, String extra) {
        return "{\"name\":\"" + name + "\",\"source\":\"cluster-secret\",\"principal\":\"" + PRINCIPAL + "\",\"realm_id\":\"" + this.realm
                + "\",\"infrastructure_id\":\"" + infrastructure + "\",\"secret_name\":\"svc-graal-keytab\",\"secret_key\":\"svc-graal.keytab\"" + extra + "}";
    }

    @Test
    @DisplayName("cluster-secret (K3) : 201 sur une infrastructure NON fiable privée à namespace propre (kvno DÉCLARÉ, rien lu) ; /infrastructure/edit exigé (403) ; lieu, noms réservés, forme : 400 ; jetons → hdfs seulement")
    void clusterSecret() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String own = "c7k2i-infra-c-" + suffix;
        String noNamespace = "c7k2i-infra-sans-ns-" + suffix;
        String runNamespace = "c7k2i-infra-run-" + suffix;
        String twin = "c7k2i-infra-jumelle-" + suffix;
        String twin2 = "c7k2i-infra-jumelle2-" + suffix;
        String shared = "c7k2i-infra-partagee-" + suffix;
        String ofB = "c7k2i-infra-b-" + suffix;
        // Revue sécurité de #954, mineur 2 : le couple (cluster, namespace). Deux infrastructures de A sur le même namespace
        // (sans empreinte : même cluster par prudence) ; une de A et une de B sur le même NOM de namespace mais deux clusters.
        String twinA = "c7k2i-infra-jumelle-a-" + suffix;
        String twinA2 = "c7k2i-infra-jumelle-a2-" + suffix;
        String otherCluster = "c7k2i-infra-autre-cluster-" + suffix;
        String otherClusterB = "c7k2i-infra-autre-cluster-b-" + suffix;
        FullContext.sql("insert into s_system.infrastructure(id, tenant_id, type, location, country, name, description, target, labels, "
                + "created, updated, allowed_instance_types, metadata, locked, trusted) values "
                + String.join(", ", infrastructure(own, A, "private", "equipe-client-" + suffix, false),
                infrastructure(noNamespace, A, "private", null, false),
                infrastructure(runNamespace, A, "private", "graal-run", true),
                infrastructure(twin, A, "private", "jumeau-" + suffix, false),
                infrastructure(twin2, B, "private", "jumeau-" + suffix, false),
                infrastructure(shared, null, "kubernetes", "partage-" + suffix, true),
                infrastructure(ofB, B, "private", "equipe-b-" + suffix, false),
                infrastructure(twinA, A, "private", "jumeau-a-" + suffix, false),
                infrastructure(twinA2, A, "private", "jumeau-a-" + suffix, false),
                infrastructure(otherCluster, A, "private", "commun-" + suffix, false),
                infrastructure(otherClusterB, B, "private", "commun-" + suffix, false)));
        FullContext.sql("update s_system.infrastructure set cluster_fingerprint = 'sha256:" + "a".repeat(64) + "' where id = '" + otherCluster + "'",
                "update s_system.infrastructure set cluster_fingerprint = 'sha256:" + "b".repeat(64) + "' where id = '" + otherClusterB + "'");
        try {
            EntityExchangeResult<String> created = alice(HttpMethod.POST, identities(), clusterSecretBody("cs", own, ",\"kvno\":7"));
            status(created, 201, null);
            JsonNode body = json(created);
            assertThat(body.get("source").asString()).isEqualTo("cluster-secret");
            assertThat(body.get("content").asString()).as("keytab par défaut").isEqualTo("keytab");
            assertThat(body.get("kvno").asInt()).as("DÉCLARÉ").isEqualTo(7);
            assertThat(body.has("enctypes_observed")).as("rien n'est lu").isFalse();
            assertThat(body.has("secret_id")).isFalse();
            assertThat(body.get("infrastructure_id").asString()).isEqualTo(own);
            EntityExchangeResult<String> tokens = alice(HttpMethod.POST, identities(), clusterSecretBody("dt", own, ",\"content\":\"delegation-token\""));
            status(tokens, 201, null);
            assertThat(json(tokens).get("content").asString()).isEqualTo("delegation-token");

            // /project/edit sans /infrastructure/edit (carole, contributrice du projet) : 403, rien d'écrit.
            FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                    + "('c7k2i-ra-c-" + suffix + "', '" + A + "', '0000-0000-0000-0005', 'c7-user-c', 'user', '" + this.project + "', 'project', now(), now())");
            try {
                status(call(HttpMethod.POST, identities(), "sub-c", A, IDENTITY, clusterSecretBody("carole", own, "")), 403, "UNAUTHORIZED");
            } finally {
                FullContext.sql("delete from s_iam.role_assignment where id = 'c7k2i-ra-c-" + suffix + "'");
            }

            String[][] cases = {
                    {clusterSecretBody("a", noNamespace, ""), "has no namespace of its own"},
                    {clusterSecretBody("b", runNamespace, ""), "is the run namespace of the platform"},
                    // L'autre infrastructure est d'un AUTRE locataire : ni compte ni nom (le compte servait d'oracle).
                    {clusterSecretBody("c", twin, ""), "is not exclusive to it on its cluster"},
                    {clusterSecretBody("c2", twinA, ""), "also the namespace of 1 other infrastructure(s) of the tenant"},
                    {clusterSecretBody("d", shared, ""), "shared between tenants"},
                    {clusterSecretBody("e", ofB, ""), "not an infrastructure of the tenant"},
                    {clusterSecretBody("f", own, "").replace("svc-graal-keytab", "0f5a8a5c1d2e3f4a5b6c7d8e9f0a1b2c3d4e5f6a-run-credentials"), "Secret that graal creates"},
                    {clusterSecretBody("g", own, "").replace("svc-graal-keytab", "kdc-" + "a".repeat(40) + "-root"), "Secret that graal creates"},
                    {clusterSecretBody("h", own, "").replace("svc-graal-keytab", "Pas_Un_Nom"), "name of a Kubernetes Secret"},
                    {clusterSecretBody("i", own, "").replace("svc-graal.keytab", "a/b"), "key of a Kubernetes Secret"},
                    {clusterSecretBody("j", own, ",\"secret_id\":\"s1\""), "takes no secret_id"},
                    {clusterSecretBody("k", own, ",\"content\":\"knox\""), "content must be keytab or delegation-token"},
                    {clusterSecretBody("l", own, "").replace("\"infrastructure_id\":\"" + own + "\",", ""), "infrastructure_id is required"},
                    {clusterSecretBody("m", own, "").replace(PRINCIPAL, "svc-graal@AUTRE.FR"), "principal must be in the realm of realm_id"},
            };
            for (String[] c : cases) {
                EntityExchangeResult<String> r = alice(HttpMethod.POST, identities(), c[0]);
                assertThat(r.getStatus().value()).as(c[0] + " → " + r.getResponseBody()).isEqualTo(400);
                assertThat(r.getResponseBody()).as(c[0]).contains("KERBEROS_IDENTITY_INVALID").contains(c[1]);
            }
            EntityExchangeResult<String> cross = alice(HttpMethod.POST, identities(), clusterSecretBody("c", twin, ""));
            assertThat(cross.getResponseBody()).as("aucun compte quand l'autre est d'un autre locataire").doesNotContain("1 other").doesNotContain(twin2);
            // Même NOM de namespace, deux clusters (empreintes différentes) : B ne fait plus tomber A.
            EntityExchangeResult<String> distinct = alice(HttpMethod.POST, identities(), clusterSecretBody("cc", otherCluster, ""));
            status(distinct, 201, null);
            assertThat(FullContext.queryString("select count(*) from s_system.kerberos_identity where project_id = '" + this.project + "'")).isEqualTo("3");

            // Des jetons de délégation ne servent qu'une connexion hdfs (400) ; la keytab, une connexion hive-metastore aussi.
            String dt = json(tokens).get("id").asString();
            EntityExchangeResult<String> hms = call(HttpMethod.POST, "/projects/" + this.project + "/connections", "sub-a", A, MediaType.APPLICATION_JSON,
                    "{\"name\":\"hms-k3\",\"type\":\"hive-metastore\",\"host\":\"hms.acme.fr\",\"port\":9083,\"kerberos_identity_id\":\"" + dt + "\"}");
            status(hms, 400, "hdfs connections only");
            EntityExchangeResult<String> hdfs = call(HttpMethod.POST, "/projects/" + this.project + "/connections", "sub-a", A, MediaType.APPLICATION_JSON,
                    "{\"name\":\"hdfs-k3\",\"type\":\"hdfs\",\"host\":\"nn.acme.fr\",\"port\":9871,\"kerberos_identity_id\":\"" + dt + "\"}");
            assertThat(hdfs.getStatus().value()).as(hdfs.getResponseBody()).isIn(200, 201);
        } finally {
            FullContext.sql("update s_system.data_connection set kerberos_identity_id = null where project_id = '" + this.project + "'",
                    "delete from s_system.data_connection where project_id = '" + this.project + "'",
                    "delete from s_system.kerberos_identity where project_id = '" + this.project + "'",
                    "delete from s_system.infrastructure where id like 'c7k2i-infra-%'");
        }
    }

    @Test
    @DisplayName("identité gérée : le principal run/<projet>@<realm du KDC géré>, posé par le serveur ; KDC sans image → 501 kerberos.kdc")
    void managedIdentity() {
        String kdc = "kdc-k2i-" + UUID.randomUUID().toString().substring(0, 8);
        FullContext.sql("insert into s_system.kerberos_kdc(id, tenant_id, infrastructure_id, realm, root_secret_id, sso_users, proxy_id, created, updated) values ('"
                + kdc + "', '" + A + "', 'infra-k2', 'C7-K2.GRAAL', 'kdc-root-k2', false, '3b2c3d4e5f60718293a4b5c6d7e8f90a', now(), now())");
        EntityExchangeResult<String> created = alice(HttpMethod.POST, identities(), "{\"name\":\"runs\",\"source\":\"managed\"}");
        status(created, 201, null);
        assertThat(json(created).get("principal").asString()).isEqualTo("run/" + this.project + "@C7-K2.GRAAL");
        assertThat(json(created).has("realm_id")).isFalse();
        status(alice(HttpMethod.POST, identities(), "{\"name\":\"runs2\",\"source\":\"managed\",\"realm_id\":\"" + kdc + "\"}"), 400, "KERBEROS_IDENTITY_INVALID");
        status(alice(HttpMethod.POST, identities(), identityBody("x", "keytab", "svc@C7-K2.GRAAL", "kt").replace(this.realm, kdc)), 400,
                "use the source managed");

        Mockito.when(this.scheduler.unavailable()).thenReturn("no image");
        status(alice(HttpMethod.POST, identities(), "{\"name\":\"runs3\",\"source\":\"managed\"}"), 501, "« kerberos.kdc »");
    }

    @Test
    @DisplayName("deux locataires : une identité de A n'existe pas pour B (404), ni sous le projet de B ni sous celui de A")
    void crossTenant() {
        String keytab = keytabSecret(new TestKeytabs.Key(PRINCIPAL, 2, AES256));
        String id = json(alice(HttpMethod.POST, identities(), identityBody("svc", "keytab", PRINCIPAL, keytab))).get("id").asString();
        status(call(HttpMethod.GET, "/projects/c7-projet-b/kerberos-identities/" + id, "sub-b", B, IDENTITY, null), 404, "KERBEROS_IDENTITY_NOT_FOUND");
        status(call(HttpMethod.DELETE, "/projects/c7-projet-b/kerberos-identities/" + id, "sub-b", B, IDENTITY, null), 404, "KERBEROS_IDENTITY_NOT_FOUND");
        status(call(HttpMethod.GET, identities() + "/" + id, "sub-b", B, IDENTITY, null), 404, null);
        assertThat(FullContext.queryString("select count(*) from s_system.kerberos_identity where id = '" + id + "'")).isEqualTo("1");
    }

    @Test
    @DisplayName("une connexion désigne l'identité (exclusivités, même projet) : relue, 409 à la suppression de l'identité, testée par le run éphémère, purgée avec le projet")
    void aConnectionDesignatesTheIdentity() {
        String keytab = keytabSecret(new TestKeytabs.Key(PRINCIPAL, 2, AES256));
        String id = json(alice(HttpMethod.POST, identities(), identityBody("svc", "keytab", PRINCIPAL, keytab))).get("id").asString();
        String connections = "/projects/" + this.project + "/connections";
        String hdfs = "{\"name\":\"lac\",\"type\":\"hdfs\",\"host\":\"nn.lac.acme.fr\",\"port\":9870";

        status(call(HttpMethod.POST, connections, "sub-a", A, MediaType.APPLICATION_JSON, hdfs + ",\"kerberos_identity_id\":\"" + id
                + "\",\"kerberos_principal\":\"" + PRINCIPAL + "\",\"kerberos_kdcs\":[\"dc1.ad.acme.fr\"]}"), 400, "CONNECTION_INVALID");
        status(call(HttpMethod.POST, connections, "sub-a", A, MediaType.APPLICATION_JSON, hdfs + ",\"kerberos_identity_id\":\"" + id
                + "\",\"kerberos_managed\":true}"), 400, "CONNECTION_INVALID");
        status(call(HttpMethod.POST, "/projects/" + this.other + "/connections", "sub-a", A, MediaType.APPLICATION_JSON,
                hdfs + ",\"kerberos_identity_id\":\"" + id + "\"}"), 400, "not a Kerberos identity of the project");
        status(call(HttpMethod.POST, connections, "sub-a", A, MediaType.APPLICATION_JSON,
                "{\"name\":\"base\",\"type\":\"postgresql\",\"host\":\"db.acme.fr\",\"kerberos_identity_id\":\"" + id + "\"}"), 400, "CONNECTION_INVALID");

        EntityExchangeResult<String> created = call(HttpMethod.POST, connections, "sub-a", A, MediaType.APPLICATION_JSON,
                hdfs + ",\"kerberos_identity_id\":\"" + id + "\",\"kerberos_service_principal\":\"nn/nn.lac.acme.fr@AD.ACME.FR\",\"username\":\"ignoré\"}");
        status(created, 201, null);
        JsonNode connection = json(created);
        String connectionId = connection.get("id").asString();
        assertThat(connection.get("kerberos_identity_id").asString()).isEqualTo(id);
        assertThat(connection.has("username")).isFalse();
        assertThat(connection.has("kerberos_principal")).isFalse();
        status(call(HttpMethod.GET, connections + "/" + connectionId, "sub-a", A, null, null), 200, id);

        status(alice(HttpMethod.DELETE, identities() + "/" + id, null), 409, "KERBEROS_IDENTITY_IN_USE");
        // K2 (PR 3) : le test passe par la sonde du run éphémère (K4), identité projetée et keytab ouverte pour l'appelant ;
        // ce contexte n'a aucune infrastructure où lancer le run : le 501 est celui du lanceur, plus celui de l'identité.
        status(call(HttpMethod.POST, connections + "/" + connectionId + "/test", "sub-a", A, MediaType.APPLICATION_JSON, "{}"), 501,
                "« connection-test/infrastructure »");

        // La suppression du projet emporte ses identités ; ses connexions (laissées en base) cessent de les désigner.
        EntityExchangeResult<String> deleted = call(HttpMethod.DELETE, "/projects/" + this.project, "sub-a", A, null, null);
        assertThat(deleted.getStatus().is2xxSuccessful()).as(deleted.getResponseBody()).isTrue();
        assertThat(FullContext.queryString("select count(*) from s_system.kerberos_identity where project_id = '" + this.project + "'")).isEqualTo("0");
        assertThat(FullContext.queryString("select count(*) from s_system.data_connection where id = '" + connectionId + "' and kerberos_identity_id is null"))
                .isEqualTo("1");
    }
}
