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
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import graal.systems.core.SystemAuthentications;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static graal.systems.system.KdcKeysTest.docker;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;

/**
 * Lot KG2b dans le VRAI graal-api (chaîne de sécurité, résolveur, RBAC, base, contrat) : {@code PATCH /kerberos/kdc},
 * {@code GET /kerberos/kdc/me/client-config}, {@code POST /kerberos/kdc/me/certificate}. Seul l'ordonnanceur Kubernetes est
 * simulé (le harnais n'a pas de cluster) : il dit « servi » et rend la liste qu'il reçoit. Puis la preuve qui compte : le
 * certificat rendu PAR LA ROUTE, avec le {@code krb5.conf} et l'autorité rendus par la route, donne un TGT
 * {@code carole@REALM} contre le VRAI KDC (image {@code runtime-images/kdc}, PKINIT, la liste que graal-api a posée), puis
 * un ticket de service ({@code kvno}). Cette partie est sautée sans Docker ou sans l'image.
 */
class ManagedKdcSsoContextTest extends FullContextTest {

    static final String KDC_ID = "kdc-sso-" + UUID.randomUUID().toString().substring(0, 8);
    static final String SECRET_ID = "kdc-root-" + UUID.randomUUID().toString().substring(0, 8);
    static final String REALM = "C7-SSO.GRAAL";
    static final String SERVICE = "HTTP/svc.sso.test";
    static final String PROXY_A = "0a1b2c3d4e5f60718293a4b5c6d7e8f9";
    /** Lot KG2c : le KDC d'un AUTRE locataire, pour l'isolation du relais. */
    static final String KDC_B = "kdc-sso-b-" + UUID.randomUUID().toString().substring(0, 8);
    static final String REALM_B = "C7-SSO-B.GRAAL";
    static final String PROXY_B = "f9e8d7c6b5a4938271605f4e3d2c1b0a";
    private static final String KEY_LABEL = "PRIVATE" + " KEY";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @MockitoBean
    ManagedKdcSchedulerAdapter scheduler;

    @org.springframework.beans.factory.annotation.Autowired
    graal.systems.system.domain.ManagedKdcManager manager;

    private int apiPort() {
        return Integer.parseInt(this.context.getEnvironment().getProperty("local.server.port"));
    }

    /** The authentications under which the scheduler was asked to act (lot KG2c: the SYSTEM of the tenant on user paths). */
    private final List<String> schedulerCallers = new java.util.concurrent.CopyOnWriteArrayList<>();

    private static final String ROOT_KEY = KdcKeysTest.randomRoot();

    private String root;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        // One root for the class: the manager caches the PKINIT authority per (KDC, secret, realm), which never change in
        // production; a new root per test under the same ids would hand out the authority of the previous one.
        this.root = ROOT_KEY;
        String a = FullContext.TENANT_A;
        FullContext.sql(
                "delete from s_system.kerberos_kdc where tenant_id = '" + a + "'",
                "insert into s_system.secret(id, tenant_id, name, data, created, updated, labels) values ('" + SECRET_ID + "', '" + a
                        + "', 'Root key of the managed Kerberos KDC', '" + Base64.getEncoder().encodeToString(this.root.getBytes(StandardCharsets.US_ASCII))
                        + "', now(), now(), '{\"kerberos_kdc\":\"" + KDC_ID + "\"}') on conflict (id) do update set data = excluded.data",
                "delete from s_system.kerberos_kdc where tenant_id = '" + FullContext.TENANT_B + "'",
                "insert into s_system.kerberos_kdc(id, tenant_id, infrastructure_id, realm, root_secret_id, sso_users, proxy_id, created, updated) values ('"
                        + KDC_ID + "', '" + a + "', 'infra-sso', '" + REALM + "', '" + SECRET_ID + "', false, '" + PROXY_A + "', now(), now())",
                "insert into s_system.kerberos_principal(id, kdc_id, tenant_id, name, kind, kvno, created) values ('svc-" + KDC_ID + "', '"
                        + KDC_ID + "', '" + a + "', '" + SERVICE + "', 'service', 1, now())");
        Mockito.when(this.scheduler.unavailable()).thenReturn(null);
        this.manager.forgetRelayAddresses();
        Mockito.when(this.scheduler.describe(any(), any())).thenAnswer(inv -> {
            ManagedKdc kdc = inv.getArgument(1);
            kdc.setHost("localhost");
            kdc.setState(ManagedKdc.RUNNING);
            return Mono.just(kdc);
        });
        Mockito.when(this.scheduler.locate(any(), any())).thenAnswer(inv -> {
            ManagedKdc kdc = inv.getArgument(1);
            kdc.setHost("localhost");
            return caller("locate").thenReturn(kdc);
        });
        // Like the cluster: a list is served once it was patched (the generation of the pods is that of the last patch).
        java.util.concurrent.atomic.AtomicReference<String> served = new java.util.concurrent.atomic.AtomicReference<>("");
        Mockito.when(this.scheduler.updatePrincipals(any(), any(), anyList())).thenAnswer(inv -> {
            served.set(entries(inv.getArgument(2)));
            return caller("updatePrincipals").then();
        });
        Mockito.when(this.scheduler.awaitPrincipals(any(), any(), anyList(), any()))
                .thenAnswer(inv -> Mono.just(entries(inv.getArgument(2)).equals(served.get())));
    }

    /** Notes who the scheduler acts for: a real scheduler reads the infrastructure under this identity (RBAC). */
    private Mono<String> caller(String gesture) {
        return ReactiveSecurityContextHolder.getContext()
                .map(c -> gesture + ":" + (SystemAuthentications.isSystem(c.getAuthentication()) ? "system" : "caller"))
                .defaultIfEmpty(gesture + ":anonymous")
                .doOnNext(this.schedulerCallers::add);
    }

    private static String entries(List<ManagedKdcPrincipal> list) {
        return list.stream().map(ManagedKdcPrincipal::entry).sorted().collect(Collectors.joining(" "));
    }

    @AfterEach
    void clean() {
        this.manager.setProxyPublicUrl("");
        FullContext.sql("delete from s_system.kerberos_kdc where tenant_id in ('" + FullContext.TENANT_A + "', '" + FullContext.TENANT_B + "')",
                "delete from s_system.kerberos_user_binding where tenant_id = '" + FullContext.TENANT_A + "'",
                "delete from s_iam.\"user\" where id like 'race-user-%'",
                "delete from s_system.secret where id = '" + SECRET_ID + "'");
    }

    // --- tokens -------------------------------------------------------------------------------------------------------

    /** Carole (sub-c) : utilisatrice du locataire A SANS affectation, par la CLI. */
    private static String cli(String subject, String username) {
        return "Bearer " + FullContext.token(FullContext.REALM_A, subject, "graal-cli", Map.of("preferred_username", username));
    }

    private static String console(String subject, String username) {
        return "Bearer " + FullContext.token(FullContext.REALM_A, subject, FullContext.UI_CLIENT, Map.of("preferred_username", username));
    }

    private EntityExchangeResult<String> get(String path, String authorization) {
        return this.client.get().uri("/api/v1" + path).accept(MediaType.APPLICATION_JSON)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", authorization)
                .exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> post(String path, String authorization, String body) {
        return this.client.post().uri("/api/v1" + path).contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", authorization).bodyValue(body)
                .exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> patch(String authorization, String body) {
        return this.client.patch().uri("/api/v1/kerberos/kdc").contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", authorization).bodyValue(body)
                .exchange().expectBody(String.class).returnResult();
    }

    private static void status(EntityExchangeResult<String> r, int expected, String code) {
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(expected);
        if (code != null) {
            assertThat(r.getResponseBody()).contains(code);
        }
    }

    private void ssoOn() {
        status(patch(console("sub-a", "alice"), "{\"sso_users\":true}"), 200, "\"sso_users\":true");
    }

    private static String publicKeyPem(KeyPair keys) {
        return "-----BEGIN PUBLIC KEY-----\\n" + Base64.getEncoder().encodeToString(keys.getPublic().getEncoded()) + "\\n-----END PUBLIC KEY-----";
    }

    private static KeyPair p256() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        return generator.generateKeyPair();
    }

    // --- refusals -----------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("jetons machine (agent, Application) : 403 sur me/* ; le jeton de la CLI : 401 hors de me/* ; aucun rôle au client de la CLI ni de la console")
    void machinesAreRefusedAndTheCliIsScoped() throws Exception {
        ssoOn();
        String key = "{\"public_key\":\"" + publicKeyPem(p256()) + "\"}";
        for (String machine : List.of("graal-agent", "app-1", FullContext.IDENTITY_A)) {
            String token = "Bearer " + FullContext.clientToken(FullContext.REALM_A, machine);
            status(post("/kerberos/kdc/me/certificate", token, key), 403, "UNAUTHORIZED");
            status(get("/kerberos/kdc/me/client-config", token), 403, "UNAUTHORIZED");
        }
        // A machine token that carries a preferred_username and the claim user is still a machine.
        String forged = "Bearer " + FullContext.token(FullContext.REALM_A, "sub-c", "graal-agent", Map.of("preferred_username", "carole", "user", "c7-user-c"));
        status(post("/kerberos/kdc/me/certificate", forged, key), 403, "UNAUTHORIZED");
        // Alice is Tenant Administrator, but a CLI token is accepted on me/* only: anywhere else 401.
        status(get("/kerberos/kdc", cli("sub-a", "alice")), 401, null);
        status(get("/projects", cli("sub-a", "alice")), 401, null);
        status(get("/kerberos/kdc", console("sub-a", "alice")), 200, REALM);
        // A public client shared by every user of the realm receives no role (it would be every CLI token's).
        for (String shared : List.of("graal-cli", FullContext.UI_CLIENT)) {
            MediaType assignment = MediaType.parseMediaType("application/vnd.graal.systems.v1.assignment+json");
            EntityExchangeResult<String> grant = this.client.post().uri("/api/v1/assignments").contentType(assignment).accept(assignment)
                    .header("X-Tenant", FullContext.TENANT_A).header("Authorization", console("sub-a", "alice"))
                    .bodyValue("{\"role_id\":\"0000-0000-0000-0001\",\"principal_type\":\"client\",\"principal_id\":\"" + shared
                            + "\",\"resource_type\":\"tenant\",\"resource_id\":\"" + FullContext.TENANT_A + "\"}")
                    .exchange().expectBody(String.class).returnResult();
            status(grant, 400, "ASSIGNMENT_PRINCIPAL_RESERVED");
        }
        assertThat(FullContext.queryString("select count(*) from s_iam.role_assignment where principal_type = 'client' and principal_id in ('graal-cli', '"
                + FullContext.UI_CLIENT + "')")).isEqualTo("0");
        assertThat(FullContext.queryString("select count(*) from s_system.kerberos_principal where kdc_id = '" + KDC_ID + "' and kind = 'user'")).isEqualTo("0");
    }

    @Test
    @DisplayName("sso_users faux : 409 ; PATCH par un membre : 403 ; par l'administrateur : 200 et le KDC repatché ; image absente : 501 ; pas de KDC : 404")
    void switchAndRefusals() throws Exception {
        String key = "{\"public_key\":\"" + publicKeyPem(p256()) + "\"}";
        status(post("/kerberos/kdc/me/certificate", cli("sub-c", "carole"), key), 409, "KERBEROS_SSO_USERS_DISABLED");
        status(get("/kerberos/kdc/me/client-config", cli("sub-c", "carole")), 409, "KERBEROS_SSO_USERS_DISABLED");
        status(patch(console("sub-c", "carole"), "{\"sso_users\":true}"), 403, "UNAUTHORIZED");
        status(patch(console("sub-a", "alice"), "{\"sso_users\":true,\"realm\":\"X\"}"), 400, "KERBEROS_KDC_INVALID");
        assertThat(FullContext.queryString("select sso_users from s_system.kerberos_kdc where id = '" + KDC_ID + "'")).isEqualTo("f");
        ssoOn();
        assertThat(FullContext.queryString("select sso_users from s_system.kerberos_kdc where id = '" + KDC_ID + "'")).isEqualTo("t");
        Mockito.verify(this.scheduler).updatePrincipals(any(), Mockito.argThat(ManagedKdc::isSsoUsers), anyList());

        Mockito.when(this.scheduler.unavailable()).thenReturn("graal.kerberos.kdc.image is empty");
        status(post("/kerberos/kdc/me/certificate", cli("sub-c", "carole"), key), 501, "kerberos.kdc");
        status(get("/kerberos/kdc/me/client-config", cli("sub-c", "carole")), 501, "kerberos.kdc");
        Mockito.when(this.scheduler.unavailable()).thenReturn(null);

        FullContext.sql("delete from s_system.kerberos_kdc where id = '" + KDC_ID + "'");
        status(post("/kerberos/kdc/me/certificate", cli("sub-c", "carole"), key), 404, "KERBEROS_KDC_NOT_FOUND");
        status(get("/kerberos/kdc/me/client-config", cli("sub-c", "carole")), 404, "KERBEROS_KDC_NOT_FOUND");
    }

    @Test
    @DisplayName("SAN = principal du jeton même si le corps en nomme un autre ; clé non P-256 : 400 ; nom unique par sub, figé dans le locataire ; supprimé = révoqué")
    void thePrincipalComesFromTheToken() throws Exception {
        ssoOn();
        status(post("/kerberos/kdc/me/certificate", cli("sub-c", "carole"), "{\"public_key\":\"pas une clé\"}"), 400, "KERBEROS_PUBLIC_KEY_INVALID");
        KeyPairGenerator p384 = KeyPairGenerator.getInstance("EC");
        p384.initialize(new ECGenParameterSpec("secp384r1"));
        status(post("/kerberos/kdc/me/certificate", cli("sub-c", "carole"), "{\"public_key\":\"" + publicKeyPem(p384.generateKeyPair()) + "\"}"),
                400, "KERBEROS_PUBLIC_KEY_INVALID");

        KeyPair keys = p256();
        // Revue de KG2e : le jeton de la console (aussi celui du connecteur MCP) lit client-config, jamais un certificat.
        status(get("/kerberos/kdc/me/client-config", console("sub-c", "carole")), 200, "\"principal\":\"carole@" + REALM + "\"");
        status(post("/kerberos/kdc/me/certificate", console("sub-c", "carole"), "{\"public_key\":\"" + publicKeyPem(keys) + "\"}"), 403, "UNAUTHORIZED");
        EntityExchangeResult<String> issued = post("/kerberos/kdc/me/certificate", cli("sub-c", "Carole"),
                "{\"public_key\":\"" + publicKeyPem(keys) + "\",\"principal\":\"alice@" + REALM + "\",\"name\":\"alice\",\"user_subject\":\"sub-a\"}");
        status(issued, 200, null);
        JsonNode body = JSON.readTree(issued.getResponseBody());
        assertThat(body.get("principal").asString()).isEqualTo("carole@" + REALM);
        X509Certificate cert = certificate(body.get("certificate_pem").asString());
        assertThat(KdcPkinitTest.sans(cert)).containsExactly("1:carole@" + REALM);
        cert.verify(new KdcPkinit(this.root).authority(REALM).getPublicKey());
        assertThat(cert.getPublicKey()).isEqualTo(keys.getPublic());
        assertThat(FullContext.queryString("select name || '|' || kind || '|' || user_subject from s_system.kerberos_principal where kdc_id = '"
                + KDC_ID + "' and kind = 'user'")).isEqualTo("carole|user|sub-c");

        // Listed for the administrator, with its kind and sub.
        EntityExchangeResult<String> list = get("/kerberos/kdc/principals", console("sub-a", "alice"));
        status(list, 200, "\"kind\":\"user\"");
        assertThat(list.getResponseBody()).contains("\"user_subject\":\"sub-c\"").contains("\"kind\":\"service\"");

        // Another sub whose user name gives the same principal: 409, never carole's.
        status(post("/kerberos/kdc/me/certificate", cli("sub-a", "carole"), "{\"public_key\":\"" + publicKeyPem(p256()) + "\"}"),
                409, "KERBEROS_USER_NAME_TAKEN");
        // Carole renamed: the frozen name stays.
        EntityExchangeResult<String> again = post("/kerberos/kdc/me/certificate", cli("sub-c", "carole.dupont"), "{\"public_key\":\"" + publicKeyPem(p256()) + "\"}");
        status(again, 200, "\"principal\":\"carole@" + REALM + "\"");

        // Deleted by the administrator: REVOKED — out of the list, never restored by carole, never given to another sub.
        String id = FullContext.queryString("select id from s_system.kerberos_principal where kdc_id = '" + KDC_ID + "' and kind = 'user'");
        assertThat(this.client.delete().uri("/api/v1/kerberos/kdc/principals/" + id).header("X-Tenant", FullContext.TENANT_A)
                .header("Authorization", console("sub-a", "alice")).exchange().expectBody(String.class).returnResult().getStatus().value()).isEqualTo(204);
        assertThat(get("/kerberos/kdc/principals", console("sub-a", "alice")).getResponseBody()).doesNotContain("\"kind\":\"user\"");
        status(post("/kerberos/kdc/me/certificate", cli("sub-a", "carole"), "{\"public_key\":\"" + publicKeyPem(p256()) + "\"}"),
                409, "KERBEROS_USER_NAME_TAKEN");
        status(post("/kerberos/kdc/me/certificate", cli("sub-c", "carole"), "{\"public_key\":\"" + publicKeyPem(p256()) + "\"}"),
                409, "KERBEROS_USER_REVOKED");
        assertThat(FullContext.queryString("select count(*) from s_system.kerberos_principal where kdc_id = '" + KDC_ID + "' and kind = 'user' and not retired"))
                .isEqualTo("0");

        // The KDC deleted then created again (same realm): the name stays carole's, in the tenant.
        FullContext.sql("delete from s_system.kerberos_kdc where id = '" + KDC_ID + "'",
                "insert into s_system.kerberos_kdc(id, tenant_id, infrastructure_id, realm, root_secret_id, sso_users, created, updated) values ('"
                        + KDC_ID + "', '" + FullContext.TENANT_A + "', 'infra-sso', '" + REALM + "', '" + SECRET_ID + "', true, now(), now())");
        status(post("/kerberos/kdc/me/certificate", cli("sub-a", "carole"), "{\"public_key\":\"" + publicKeyPem(p256()) + "\"}"),
                409, "KERBEROS_USER_NAME_TAKEN");
        status(post("/kerberos/kdc/me/certificate", cli("sub-c", "carole.dupont"), "{\"public_key\":\"" + publicKeyPem(p256()) + "\"}"),
                200, "\"principal\":\"carole@" + REALM + "\"");
    }

    @Test
    @DisplayName("plafond : 500 utilisateurs servis, le suivant : 409 KERBEROS_USER_LIMIT")
    void cap() throws Exception {
        ssoOn();
        FullContext.sql("insert into s_system.kerberos_principal(id, kdc_id, tenant_id, name, kind, user_subject, kvno, created) "
                + "select 'cap-' || g || '-" + KDC_ID + "', '" + KDC_ID + "', '" + FullContext.TENANT_A + "', 'u' || g, 'user', 'cap-sub-' || g, 1, now() "
                + "from generate_series(1, 500) g");
        status(post("/kerberos/kdc/me/certificate", cli("sub-c", "carole"), "{\"public_key\":\"" + publicKeyPem(p256()) + "\"}"),
                409, "KERBEROS_USER_LIMIT");
        assertThat(FullContext.queryString("select count(*) from s_system.kerberos_principal where kdc_id = '" + KDC_ID + "' and name = 'carole'")).isEqualTo("0");
    }

    // --- the real KDC -------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("bout en bout : client-config + certificat PAR LES ROUTES → kinit -X contre le VRAI KDC (liste posée par graal-api) → TGT carole@REALM, puis kvno d'un service")
    void kinitWithWhatTheRoutesGave(@TempDir Path dir) throws Exception {
        assumeTrue(KdcPkinitTest.imageHasPkinit(), "Docker ou l'image " + KdcKeysTest.IMAGE + " avec PKINIT absent (runtime-images/kdc)");
        ssoOn();
        KeyPair keys = p256();
        EntityExchangeResult<String> issued = post("/kerberos/kdc/me/certificate", cli("sub-c", "carole"), "{\"public_key\":\"" + publicKeyPem(keys) + "\"}");
        status(issued, 200, null);
        EntityExchangeResult<String> config = get("/kerberos/kdc/me/client-config", cli("sub-c", "carole"));
        status(config, 200, "\"principal\":\"carole@" + REALM + "\"");
        assertThat(config.getResponseBody()).doesNotContain("proxy_url");
        JsonNode conf = JSON.readTree(config.getResponseBody());
        JsonNode cert = JSON.readTree(issued.getResponseBody());

        // The list graal-api handed to the KDC (last patch), as the image reads it.
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ManagedKdcPrincipal>> lists = ArgumentCaptor.forClass(List.class);
        Mockito.verify(this.scheduler, Mockito.atLeastOnce()).updatePrincipals(any(), any(), lists.capture());
        String principals = lists.getValue().stream().map(ManagedKdcPrincipal::entry).sorted().collect(Collectors.joining(" "));
        assertThat(principals).isEqualTo(SERVICE + ":1 carole:1:sso");

        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.writeString(dir.resolve("root"), this.root + "\n");
        Files.writeString(dir.resolve("ca.pem"), conf.get("ca_pem").asString());
        // The workstation: krb5.conf as rendered, the anchor where it wrote ca_pem; in the container the KDC listens on 8888.
        Files.writeString(dir.resolve("krb5.conf"), conf.get("krb5_conf").asString()
                .replace(KerberosUserSso.ANCHORS_PLACEHOLDER, "/kt/ca.pem").replace("kdc = localhost:88\n", "kdc = localhost:8888\n"));
        Files.writeString(dir.resolve("carole.crt"), cert.get("certificate_pem").asString());
        Files.writeString(dir.resolve("carole.key"), "-----BEGIN " + KEY_LABEL + "-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(keys.getPrivate().getEncoded())
                + "\n-----END " + KEY_LABEL + "-----\n");
        try (var files = Files.list(dir)) {
            for (Path f : files.toList()) {
                Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-r--r--"));
            }
        }
        String name = "graal-kdcsso-" + UUID.randomUUID().toString().substring(0, 8);
        try {
            KdcKeysTest.Result started = docker(List.of("run", "-d", "--name", name, "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges",
                    "--tmpfs", "/var/lib/graal-kdc:rw,mode=1777", "--tmpfs", "/tmp:rw,mode=1777",
                    "-v", dir + ":/kt:ro", "-e", "GRAAL_KDC_ROOT_FILE=/kt/root",
                    "-e", "GRAAL_KDC_REALM=" + REALM, "-e", "GRAAL_KDC_PKINIT=1",
                    "-e", "GRAAL_KDC_PRINCIPALS=" + principals, KdcKeysTest.IMAGE));
            assertThat(started.exit()).as(started.output()).isZero();
            boolean up = false;
            for (int i = 0; i < 60 && !up; i++) {
                up = docker(List.of("logs", name)).output().contains("commencing operation");
                if (!up) {
                    Thread.sleep(500);
                }
            }
            assertThat(up).as(docker(List.of("logs", name)).output()).isTrue();
            String cc = "FILE:/tmp/cc-" + UUID.randomUUID();
            KdcKeysTest.Result tgt = docker(List.of("exec", "-e", "KRB5_CONFIG=/kt/krb5.conf", "-e", "KRB5CCNAME=" + cc, name, "bash", "-c",
                    "kinit -X X509_user_identity=FILE:/kt/carole.crt,/kt/carole.key carole@" + REALM + " </dev/null && klist && kvno "
                            + SERVICE + "@" + REALM + " && klist"));
            assertThat(tgt.exit()).as(tgt.output()).isZero();
            assertThat(tgt.output()).contains("Default principal: carole@" + REALM).contains("krbtgt/" + REALM + "@" + REALM)
                    .contains(SERVICE + "@" + REALM + ": kvno = 1");
            assertThat(docker(List.of("logs", name)).output()).doesNotContain(this.root);
        } finally {
            docker(List.of("rm", "-f", name));
        }
    }

    // --- lot KG2c : le relais KKDCP -----------------------------------------------------------------------------------

    /** Tenant B's KDC (another realm, its own proxy id), issuing to users. */
    private void seedTenantB() {
        FullContext.sql("insert into s_system.kerberos_kdc(id, tenant_id, infrastructure_id, realm, root_secret_id, sso_users, proxy_id, created, updated) values ('"
                + KDC_B + "', '" + FullContext.TENANT_B + "', 'infra-sso-b', '" + REALM_B + "', 'secret-b', true, '" + PROXY_B + "', now(), now())");
    }

    private EntityExchangeResult<byte[]> kkdcp(String proxyId, String contentType, byte[] body) {
        return kkdcp(proxyId, contentType, body, Map.of());
    }

    private EntityExchangeResult<byte[]> kkdcp(String proxyId, String contentType, byte[] body, Map<String, String> headers) {
        var spec = this.client.post().uri("/api/v1/kerberos/kdcproxy/" + proxyId);
        if (contentType != null) {
            spec = spec.contentType(MediaType.parseMediaType(contentType));
        }
        for (Map.Entry<String, String> header : headers.entrySet()) {
            spec = spec.header(header.getKey(), header.getValue());
        }
        return spec.bodyValue(body).exchange().expectBody(byte[].class).returnResult();
    }

    /** The body as a stream of chunks: no Content-Length, Transfer-Encoding chunked (the relay reads it without going past). */
    private EntityExchangeResult<byte[]> kkdcpChunked(String proxyId, String contentType, byte[] body) {
        var spec = this.client.post().uri("/api/v1/kerberos/kdcproxy/" + proxyId);
        if (contentType != null) {
            spec = spec.contentType(MediaType.parseMediaType(contentType));
        }
        org.springframework.core.io.buffer.DefaultDataBufferFactory buffers = org.springframework.core.io.buffer.DefaultDataBufferFactory.sharedInstance;
        reactor.core.publisher.Flux<org.springframework.core.io.buffer.DataBuffer> chunks = reactor.core.publisher.Flux.range(0, (body.length + 4095) / 4096)
                .map(i -> buffers.wrap(java.util.Arrays.copyOfRange(body, i * 4096, Math.min(body.length, (i + 1) * 4096))));
        return spec.body(chunks, org.springframework.core.io.buffer.DataBuffer.class).exchange().expectBody(byte[].class).returnResult();
    }

    private static String text(EntityExchangeResult<byte[]> r) {
        return r.getResponseBody() == null ? "" : new String(r.getResponseBody(), StandardCharsets.UTF_8);
    }

    /** A KDC that answers « reply:<n bytes received> » to each framed message, and counts. */
    private static final class FakeKdc implements AutoCloseable {
        final java.net.ServerSocket server;
        final java.util.concurrent.atomic.AtomicInteger requests = new java.util.concurrent.atomic.AtomicInteger();

        FakeKdc() throws java.io.IOException {
            this.server = new java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress());
            Thread.ofVirtual().start(() -> {
                while (!this.server.isClosed()) {
                    try (java.net.Socket socket = this.server.accept()) {
                        java.io.DataInputStream in = new java.io.DataInputStream(socket.getInputStream());
                        byte[] body = new byte[in.readInt()];
                        in.readFully(body);
                        this.requests.incrementAndGet();
                        socket.getOutputStream().write(KdcProxyMessage.frame(("reply:" + body.length).getBytes(StandardCharsets.US_ASCII)));
                    } catch (java.io.IOException e) {
                        // closed
                    }
                }
            });
        }

        int port() {
            return this.server.getLocalPort();
        }

        @Override
        public void close() throws java.io.IOException {
            this.server.close();
        }
    }

    @Test
    @DisplayName("KKDCP par le vrai graal-api, SANS jeton : 200 application/kerberos du seul KDC de ce proxyId ; 404 identique pour inconnu, autre realm, sso_users faux, KDC d'un autre locataire ; 400, 413 (chunked compris), 415 ; requête de navigateur 400 avant le débit ; 429")
    void theRelayIsAnonymousIsolatedAndUniform() throws Exception {
        ssoOn();
        seedTenantB();
        try (FakeKdc kdcA = new FakeKdc(); FakeKdc kdcB = new FakeKdc()) {
            Mockito.when(this.scheduler.relayAddress(any(), any())).thenAnswer(inv -> {
                ManagedKdc kdc = inv.getArgument(1);
                return caller("relayAddress:" + kdc.getId())
                        .thenReturn(new ManagedKdcSchedulerAdapter.KdcAddress("127.0.0.1", KDC_ID.equals(kdc.getId()) ? kdcA.port() : kdcB.port()));
            });
            // Revue de DK1 (2026-12-06) : the proxyId of a KDC relays TGS-REQ ONLY (per-user proxyIds carry the AS-REQ).
            byte[] asReq = KdcProxyMessage.frame(new byte[]{0x6c, 0x03, 0x02, 0x01, 0x05});
            EntityExchangeResult<byte[]> ok = kkdcp(PROXY_A, "application/kerberos", KdcProxyMessage.encodeRequest(asReq, REALM));
            assertThat(ok.getStatus().value()).as(text(ok)).isEqualTo(200);
            assertThat(ok.getResponseHeaders().getContentType().toString()).isEqualTo("application/kerberos");
            assertThat(KdcProxyMessage.decodeReply(ok.getResponseBody())).isEqualTo(KdcProxyMessage.frame("reply:5".getBytes(StandardCharsets.US_ASCII)));
            assertThat(kdcA.requests.get()).isEqualTo(1);
            // The address is asked as the SYSTEM of tenant A (a real scheduler reads its infrastructure).
            assertThat(this.schedulerCallers).contains("relayAddress:" + KDC_ID + ":system");

            // B's proxy reaches B's KDC only.
            EntityExchangeResult<byte[]> b = kkdcp(PROXY_B, "application/kerberos", KdcProxyMessage.encodeRequest(asReq, REALM_B));
            assertThat(b.getStatus().value()).as(text(b)).isEqualTo(200);
            assertThat(kdcB.requests.get()).isEqualTo(1);
            assertThat(kdcA.requests.get()).isEqualTo(1);

            // One 404 for all: unknown, A's realm through B's proxy, B's realm through A's proxy, sso_users false.
            EntityExchangeResult<byte[]> unknown = kkdcp("c".repeat(32), "application/kerberos", KdcProxyMessage.encodeRequest(asReq, REALM));
            assertThat(unknown.getStatus().value()).isEqualTo(404);
            assertThat(text(unknown)).contains("KERBEROS_KDC_PROXY_NOT_FOUND");
            List<EntityExchangeResult<byte[]>> refused = new java.util.ArrayList<>();
            refused.add(kkdcp(PROXY_B, "application/kerberos", KdcProxyMessage.encodeRequest(asReq, REALM)));
            refused.add(kkdcp(PROXY_A, "application/kerberos", KdcProxyMessage.encodeRequest(asReq, REALM_B)));
            refused.add(kkdcp("not-hex", "application/kerberos", KdcProxyMessage.encodeRequest(asReq, REALM)));
            // An AS-REQ through the proxyId of a KDC: the same 404 (no name tried through it any more).
            refused.add(kkdcp(PROXY_A, "application/kerberos", KdcProxyMessage.encodeRequest(KdcProxyMessage.encodeAsReq("carole", REALM), REALM)));
            FullContext.sql("update s_system.kerberos_kdc set sso_users = false where id = '" + KDC_B + "'");
            refused.add(kkdcp(PROXY_B, "application/kerberos", KdcProxyMessage.encodeRequest(asReq, REALM_B)));
            for (EntityExchangeResult<byte[]> r : refused) {
                assertThat(r.getStatus().value()).isEqualTo(404);
                assertThat(text(r)).isEqualTo(text(unknown));
            }
            assertThat(kdcA.requests.get()).isEqualTo(1);
            assertThat(kdcB.requests.get()).isEqualTo(1);

            // Envelope and transport refusals, before any lookup.
            assertThat(kkdcp(PROXY_A, "application/kerberos", new byte[]{1, 2, 3}).getStatus().value()).isEqualTo(400);
            // 2026-11-27: a KRB-ERROR (anything but an AS-REQ or a TGS-REQ) never reaches the KDC: the same 400 for A and an unknown id.
            byte[] krbError = KdcProxyMessage.encodeRequest(KdcProxyMessage.frame(new byte[]{0x7e, 0x03, 0x02, 0x01, 0x05}), REALM);
            EntityExchangeResult<byte[]> notAsReq = kkdcp(PROXY_A, "application/kerberos", krbError);
            assertThat(notAsReq.getStatus().value()).isEqualTo(400);
            assertThat(text(notAsReq)).contains("KERBEROS_KDC_PROXY_MESSAGE_INVALID").contains("neither an AS-REQ");
            EntityExchangeResult<byte[]> notAsReqUnknown = kkdcp("c".repeat(32), "application/kerberos", krbError);
            assertThat(notAsReqUnknown.getStatus().value()).isEqualTo(400);
            assertThat(kdcA.requests.get()).isEqualTo(1);
            byte[] badLength = asReq.clone();
            badLength[3] = 9;
            EntityExchangeResult<byte[]> lying = kkdcp(PROXY_A, "application/kerberos", KdcProxyMessage.encodeRequest(badLength, REALM));
            assertThat(lying.getStatus().value()).isEqualTo(400);
            assertThat(text(lying)).contains("KERBEROS_KDC_PROXY_MESSAGE_INVALID").contains("TCP length");
            assertThat(kkdcp(PROXY_A, "application/json", KdcProxyMessage.encodeRequest(asReq, REALM)).getStatus().value()).isEqualTo(415);
            assertThat(kkdcp(PROXY_A, "application/kerberos", new byte[KdcProxyMessage.MAX_REQUEST + 1]).getStatus().value()).isEqualTo(413);
            assertThat(kdcA.requests.get()).isEqualTo(1);
            // 2026-12-04: the KKDCP client of Windows Server 2025 sends NO Content-Type (measured: User-Agent kerberos/1.0,
            // Content-Length, nothing else). Accepted as application/kerberos, the body still checked as a KDC-PROXY-MESSAGE.
            EntityExchangeResult<byte[]> windows = kkdcp(PROXY_A, null, KdcProxyMessage.encodeRequest(asReq, REALM));
            assertThat(windows.getStatus().value()).isEqualTo(200);
            assertThat(windows.getResponseHeaders().getContentType().toString()).isEqualTo("application/kerberos");
            assertThat(kdcA.requests.get()).isEqualTo(2);
            assertThat(kkdcp(PROXY_A, null, new byte[]{1, 2, 3}).getStatus().value()).isEqualTo(400);
            assertThat(kdcA.requests.get()).isEqualTo(2);

            // Every other type is still 415 — the three types a page may send without a preflight included.
            for (String simple : List.of("text/plain", "application/x-www-form-urlencoded", "multipart/form-data; boundary=x")) {
                EntityExchangeResult<byte[]> typed = kkdcp(PROXY_A, simple, KdcProxyMessage.encodeRequest(asReq, REALM));
                assertThat(typed.getStatus().value()).as(simple).isEqualTo(415);
                assertThat(text(typed)).contains("KERBEROS_KDC_PROXY_MESSAGE_INVALID");
            }
            // Over 32 KiB: 413 without Content-Type, and without Content-Length (chunked: read without going past).
            assertThat(kkdcp(PROXY_A, null, new byte[KdcProxyMessage.MAX_REQUEST + 1]).getStatus().value()).isEqualTo(413);
            EntityExchangeResult<byte[]> chunked = kkdcpChunked(PROXY_A, "application/kerberos", new byte[KdcProxyMessage.MAX_REQUEST + 1]);
            assertThat(chunked.getRequestHeaders().getContentLength()).isEqualTo(-1);
            assertThat(chunked.getStatus().value()).as(text(chunked)).isEqualTo(413);
            assertThat(text(chunked)).contains("KERBEROS_KDC_PROXY_MESSAGE_INVALID");
            EntityExchangeResult<byte[]> chunkedNoType = kkdcpChunked(PROXY_A, null, new byte[KdcProxyMessage.MAX_REQUEST + 1]);
            assertThat(chunkedNoType.getStatus().value()).isEqualTo(413);
            // A chunked request within the limit is relayed (a client may stream its body).
            EntityExchangeResult<byte[]> chunkedOk = kkdcpChunked(PROXY_A, null, KdcProxyMessage.encodeRequest(asReq, REALM));
            assertThat(chunkedOk.getStatus().value()).as(text(chunkedOk)).isEqualTo(200);
            assertThat(kdcA.requests.get()).isEqualTo(3);

            // 2026-12-05: a request a web PAGE makes the browser send (fetch no-cors of a Uint8Array, sendBeacon of an untyped
            // Blob: no preflight) carries Origin or Sec-Fetch-*; no KKDCP client sends them (MIT k5tls, Windows kerberos/1.0,
            // captured). Refused 400 before the rate and the KDC, whatever the proxyId: the same body for A and an unknown id.
            byte[] valid = KdcProxyMessage.encodeRequest(asReq, REALM);
            List<Map<String, String>> browsers = List.of(
                    Map.of("Origin", "https://evil.example"),
                    Map.of("Origin", "null"),
                    Map.of("Sec-Fetch-Mode", "no-cors"),
                    Map.of("Sec-Fetch-Site", "cross-site"),
                    Map.of("Sec-Fetch-Site", "same-origin", "Sec-Fetch-Mode", "cors"));
            EntityExchangeResult<byte[]> firstRefusal = null;
            for (Map<String, String> browser : browsers) {
                for (String contentType : java.util.Arrays.asList(null, "application/kerberos", "text/plain")) {
                    for (String proxy : List.of(PROXY_A, "e".repeat(32))) {
                        EntityExchangeResult<byte[]> refusal = kkdcp(proxy, contentType, valid, browser);
                        assertThat(refusal.getStatus().value()).as(browser + " " + contentType + " " + proxy).isEqualTo(400);
                        assertThat(text(refusal)).contains("KERBEROS_KDC_PROXY_MESSAGE_INVALID").contains("browser");
                        firstRefusal = firstRefusal == null ? refusal : firstRefusal;
                        assertThat(text(refusal)).isEqualTo(text(firstRefusal));
                    }
                }
            }
            // 45 refusals of an UNKNOWN id with a valid envelope never reached the relay: counted in the budget of the unknown
            // ids (40 per minute in the harness, a few already spent above), they would have turned into 429.
            for (int i = 0; i < 30; i++) {
                assertThat(kkdcp("e".repeat(32), null, valid, Map.of("Sec-Fetch-Mode", "no-cors")).getStatus().value()).isEqualTo(400);
            }
            assertThat(kdcA.requests.get()).isEqualTo(3);
            // Without those headers and without Content-Type: still 200 (Windows).
            assertThat(kkdcp(PROXY_A, null, valid).getStatus().value()).isEqualTo(200);
            assertThat(kdcA.requests.get()).isEqualTo(4);

            // The budget of the UNKNOWN proxy ids of the replica (40 per minute in the harness): a sweep gets 429.
            String probe = "d".repeat(32);
            int status = 0;
            for (int i = 0; i < 45 && status != 429; i++) {
                status = kkdcp(probe, "application/kerberos", KdcProxyMessage.encodeRequest(asReq, REALM)).getStatus().value();
            }
            assertThat(status).isEqualTo(429);
        }
    }

    @Test
    @DisplayName("les routes me/* agissent sur le cluster comme SYSTÈME du locataire (un membre sans affectation n'a pas /infrastructure/read)")
    void userPathsActOnTheClusterAsTheSystem() throws Exception {
        ssoOn();
        this.schedulerCallers.clear();
        status(get("/kerberos/kdc/me/client-config", cli("sub-c", "carole")), 200, null);
        status(post("/kerberos/kdc/me/certificate", cli("sub-c", "carole"), "{\"public_key\":\"" + publicKeyPem(p256()) + "\"}"), 200, null);
        assertThat(this.schedulerCallers).contains("locate:system", "updatePrincipals:system").doesNotContain("locate:caller", "updatePrincipals:caller");
    }

    @Test
    @DisplayName("rétablir : l'administrateur liste les révoqués (include_retired) et en rétablit un ; carole reçoit de nouveau un certificat")
    void restoreARevokedUser() throws Exception {
        ssoOn();
        status(post("/kerberos/kdc/me/certificate", cli("sub-c", "carole"), "{\"public_key\":\"" + publicKeyPem(p256()) + "\"}"), 200, null);
        String id = FullContext.queryString("select id from s_system.kerberos_principal where kdc_id = '" + KDC_ID + "' and kind = 'user'");
        assertThat(this.client.delete().uri("/api/v1/kerberos/kdc/principals/" + id).header("X-Tenant", FullContext.TENANT_A)
                .header("Authorization", console("sub-a", "alice")).exchange().expectBody(String.class).returnResult().getStatus().value()).isEqualTo(204);
        status(post("/kerberos/kdc/me/certificate", cli("sub-c", "carole"), "{\"public_key\":\"" + publicKeyPem(p256()) + "\"}"), 409, "KERBEROS_USER_REVOKED");
        status(get("/kerberos/kdc/principals?include_retired=true", console("sub-a", "alice")), 200, "\"retired\":true");
        assertThat(get("/kerberos/kdc/principals", console("sub-a", "alice")).getResponseBody()).doesNotContain("carole");
        // Carole cannot restore herself; the administrator can.
        status(post("/kerberos/kdc/principals/" + id + "/restore", console("sub-c", "carole"), ""), 403, "UNAUTHORIZED");
        status(post("/kerberos/kdc/principals/" + id + "/restore", console("sub-a", "alice"), ""), 200, "\"principal\":\"carole@" + REALM + "\"");
        status(post("/kerberos/kdc/me/certificate", cli("sub-c", "carole"), "{\"public_key\":\"" + publicKeyPem(p256()) + "\"}"), 200, "\"principal\":\"carole@" + REALM + "\"");
        status(post("/kerberos/kdc/principals/unknown-id/restore", console("sub-a", "alice"), ""), 404, "KERBEROS_PRINCIPAL_NOT_FOUND");
    }

    @Test
    @DisplayName("plafond SOUS VERROU : 499 utilisateurs, 12 créations simultanées → exactement 1 passe, 11 reçoivent 409 KERBEROS_USER_LIMIT")
    void theCapHoldsUnderConcurrency() throws Exception {
        ssoOn();
        FullContext.sql("insert into s_system.kerberos_principal(id, kdc_id, tenant_id, name, kind, user_subject, kvno, created) "
                + "select 'cap-' || g || '-" + KDC_ID + "', '" + KDC_ID + "', '" + FullContext.TENANT_A + "', 'u' || g, 'user', 'cap-sub-' || g, 1, now() "
                + "from generate_series(1, 499) g",
                // Twelve real users of tenant A (the resolver refuses a token whose sub graal does not know).
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) "
                        + "select 'race-user-' || g, '" + FullContext.TENANT_A + "', 'race-' || g, 'racer' || g, '***', 'racer' || g || '@graal.test', false, now(), now() "
                        + "from generate_series(0, 11) g on conflict do nothing");
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(12);
        try {
            List<java.util.concurrent.Future<Integer>> calls = new java.util.ArrayList<>();
            java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
            for (int i = 0; i < 12; i++) {
                String sub = "race-" + i;
                String name = "racer" + i;
                String key = "{\"public_key\":\"" + publicKeyPem(p256()) + "\"}";
                calls.add(pool.submit(() -> {
                    start.await();
                    return post("/kerberos/kdc/me/certificate", cli(sub, name), key).getStatus().value();
                }));
            }
            start.countDown();
            List<Integer> statuses = new java.util.ArrayList<>();
            for (var call : calls) {
                statuses.add(call.get(60, java.util.concurrent.TimeUnit.SECONDS));
            }
            assertThat(statuses).as(statuses.toString()).containsOnly(200, 409);
            assertThat(FullContext.queryString("select count(*) from s_system.kerberos_principal where kdc_id = '" + KDC_ID + "' and kind = 'user' and not retired"))
                    .as(statuses.toString()).isEqualTo(String.valueOf(499 + statuses.stream().filter(s -> s == 200).count()));
            assertThat(statuses.stream().filter(s -> s == 200).count()).as(statuses.toString()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("bout en bout HORS cluster : client-config rend proxy_url ; kinit -X puis kvno À TRAVERS le relais HTTPS (TLS de l'edge simulé → graal-api → VRAI KDC) ; le proxyId de B ne mène pas au KDC de A")
    void kinitThroughTheHttpsRelay(@TempDir Path dir) throws Exception {
        assumeTrue(KdcPkinitTest.imageHasPkinit(), "Docker ou l'image " + KdcKeysTest.IMAGE + " avec PKINIT absent (runtime-images/kdc)");
        ssoOn();
        seedTenantB();
        String host = "host.docker.internal";
        String name = "graal-kkdcp-" + UUID.randomUUID().toString().substring(0, 8);
        try (TlsTerminator edge = new TlsTerminator(host, apiPort())) {
            String base = "https://" + host + ":" + edge.port();
            this.manager.setProxyPublicUrl(base);
            KeyPair keys = p256();
            EntityExchangeResult<String> issued = post("/kerberos/kdc/me/certificate", cli("sub-c", "carole"), "{\"public_key\":\"" + publicKeyPem(keys) + "\"}");
            status(issued, 200, null);
            EntityExchangeResult<String> config = get("/kerberos/kdc/me/client-config", cli("sub-c", "carole"));
            status(config, 200, "\"proxy_url\":\"" + base + "/api/v1/kerberos/kdcproxy/");
            JsonNode conf = JSON.readTree(config.getResponseBody());
            // Revue de DK1 (2026-12-06) : the proxyId is CAROLE's, never the KDC's.
            String proxyUrl = conf.get("proxy_url").asString();
            String carolesProxy = proxyUrl.substring(proxyUrl.lastIndexOf('/') + 1);
            assertThat(carolesProxy).matches("^[0-9a-f]{32}$").isNotEqualTo(PROXY_A).isNotEqualTo(PROXY_B);
            String krb5 = conf.get("krb5_conf").asString();
            assertThat(krb5).contains("        kdc = " + base + "/api/v1/kerberos/kdcproxy/" + carolesProxy + "\n").doesNotContain("localhost:88")
                    .doesNotContain(PROXY_A);
            JsonNode cert = JSON.readTree(issued.getResponseBody());

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<ManagedKdcPrincipal>> lists = ArgumentCaptor.forClass(List.class);
            Mockito.verify(this.scheduler, Mockito.atLeastOnce()).updatePrincipals(any(), any(), lists.capture());
            String principals = lists.getValue().stream().map(ManagedKdcPrincipal::entry).sorted().collect(Collectors.joining(" "));

            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"));
            Files.writeString(dir.resolve("root"), this.root + "\n");
            Files.writeString(dir.resolve("ca.pem"), conf.get("ca_pem").asString());
            Files.writeString(dir.resolve("edge-ca.pem"), edge.caPem());
            // The workstation: the krb5.conf as rendered, the PKINIT anchor where it wrote ca_pem, and (a private edge) the
            // authority of the edge's TLS certificate as http_anchors. Nothing else changed: the kdc is the HTTPS relay.
            String workstation = krb5.replace(KerberosUserSso.ANCHORS_PLACEHOLDER, "/kt/ca.pem")
                    .replace("        pkinit_eku_checking = kpKDC\n", "        pkinit_eku_checking = kpKDC\n        http_anchors = FILE:/kt/edge-ca.pem\n");
            Files.writeString(dir.resolve("krb5.conf"), workstation);
            // The same workstation pointed at tenant B's proxy, for A's realm; and at the former proxyId of A's KDC (KG2c).
            Files.writeString(dir.resolve("krb5-b.conf"), workstation.replace(carolesProxy, PROXY_B));
            Files.writeString(dir.resolve("krb5-kdc.conf"), workstation.replace(carolesProxy, PROXY_A));
            Files.writeString(dir.resolve("carole.crt"), cert.get("certificate_pem").asString());
            Files.writeString(dir.resolve("carole.key"), "-----BEGIN " + KEY_LABEL + "-----\n"
                    + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(keys.getPrivate().getEncoded())
                    + "\n-----END " + KEY_LABEL + "-----\n");
            try (var files = Files.list(dir)) {
                for (Path f : files.toList()) {
                    Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-r--r--"));
                }
            }
            KdcKeysTest.Result started = docker(List.of("run", "-d", "--name", name, "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges",
                    "--tmpfs", "/var/lib/graal-kdc:rw,mode=1777", "--tmpfs", "/tmp:rw,mode=1777", "-p", "127.0.0.1::8888",
                    "-v", dir + ":/kt:ro", "-e", "GRAAL_KDC_ROOT_FILE=/kt/root",
                    "-e", "GRAAL_KDC_REALM=" + REALM, "-e", "GRAAL_KDC_PKINIT=1",
                    "-e", "GRAAL_KDC_PRINCIPALS=" + principals, KdcKeysTest.IMAGE));
            assertThat(started.exit()).as(started.output()).isZero();
            boolean up = false;
            for (int i = 0; i < 60 && !up; i++) {
                up = docker(List.of("logs", name)).output().contains("commencing operation");
                if (!up) {
                    Thread.sleep(500);
                }
            }
            assertThat(up).as(docker(List.of("logs", name)).output()).isTrue();
            String published = docker(List.of("port", name, "8888/tcp")).output().trim().lines().findFirst().orElseThrow();
            int kdcPort = Integer.parseInt(published.substring(published.lastIndexOf(':') + 1));
            // graal computes the address of the KDC; here, the port published on the loopback of the host.
            Mockito.when(this.scheduler.relayAddress(any(), any())).thenAnswer(inv -> {
                ManagedKdc kdc = inv.getArgument(1);
                return caller("relayAddress:" + kdc.getId()).thenReturn(new ManagedKdcSchedulerAdapter.KdcAddress("127.0.0.1",
                        KDC_ID.equals(kdc.getId()) ? kdcPort : 1));
            });

            // A workstation off the cluster: ANOTHER container, which knows the KDC only as the HTTPS URL of graal.
            List<String> workstationRun = List.of("run", "--rm", "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges",
                    "--add-host", host + ":host-gateway", "--tmpfs", "/tmp:rw,mode=1777", "-v", dir + ":/kt:ro",
                    "-e", "KRB5CCNAME=FILE:/tmp/cc", "--entrypoint", "bash");
            List<String> throughA = new java.util.ArrayList<>(workstationRun);
            throughA.addAll(List.of("-e", "KRB5_CONFIG=/kt/krb5.conf", "-e", "KRB5_TRACE=/dev/stderr", KdcKeysTest.IMAGE, "-c",
                    "kinit -X X509_user_identity=FILE:/kt/carole.crt,/kt/carole.key carole@" + REALM + " </dev/null && klist && kvno "
                            + SERVICE + "@" + REALM + " && klist"));
            KdcKeysTest.Result tgt = docker(throughA);
            assertThat(tgt.exit()).as(tgt.output() + "\n--- KDC\n" + docker(List.of("logs", name)).output()).isZero();
            assertThat(tgt.output()).contains("Default principal: carole@" + REALM).contains("krbtgt/" + REALM + "@" + REALM)
                    .contains(SERVICE + "@" + REALM + ": kvno = 1");
            assertThat(edge.connections()).as("HTTPS connections to the edge").isGreaterThanOrEqualTo(2);
            String kdcLog = docker(List.of("logs", name)).output();
            assertThat(kdcLog).contains("AS_REQ").contains("TGS_REQ").doesNotContain(this.root);
            assertThat(this.schedulerCallers).contains("relayAddress:" + KDC_ID + ":system");

            // Isolation: through B's proxy, A's realm is refused (404) — B's KDC is never asked for, A's KDC never reached.
            long asksForB = this.schedulerCallers.stream().filter(c -> c.startsWith("relayAddress:" + KDC_B)).count();
            int asReqsBefore = count(kdcLog, "AS_REQ");
            List<String> throughB = new java.util.ArrayList<>(workstationRun);
            throughB.addAll(List.of("-e", "KRB5_CONFIG=/kt/krb5-b.conf", KdcKeysTest.IMAGE, "-c",
                    "kinit -X X509_user_identity=FILE:/kt/carole.crt,/kt/carole.key carole@" + REALM + " </dev/null"));
            KdcKeysTest.Result refused = docker(throughB);
            assertThat(refused.exit()).as(refused.output()).isNotZero();
            assertThat(this.schedulerCallers.stream().filter(c -> c.startsWith("relayAddress:" + KDC_B)).count()).isEqualTo(asksForB);
            assertThat(count(docker(List.of("logs", name)).output(), "AS_REQ")).isEqualTo(asReqsBefore);
            // Revue de DK1 : through carole's OWN proxyId, the AS-REQ of ANOTHER name (dave, a real kinit of MIT) is the 404 of
            // the relay — the KDC never sees it (no « client not found » to read); through the former proxyId of the KDC,
            // carole's own AS-REQ is refused too (TGS-REQ only there).
            for (String[] attempt : List.of(new String[]{"/kt/krb5.conf", "dave"}, new String[]{"/kt/krb5-kdc.conf", "carole"})) {
                List<String> other = new java.util.ArrayList<>(workstationRun);
                other.addAll(List.of("-e", "KRB5_CONFIG=" + attempt[0], KdcKeysTest.IMAGE, "-c",
                        "kinit -X X509_user_identity=FILE:/kt/carole.crt,/kt/carole.key " + attempt[1] + "@" + REALM + " </dev/null"));
                KdcKeysTest.Result no = docker(other);
                assertThat(no.exit()).as(attempt[0] + " " + attempt[1] + " : " + no.output()).isNotZero();
                assertThat(count(docker(List.of("logs", name)).output(), "AS_REQ")).as(attempt[0] + " " + attempt[1]).isEqualTo(asReqsBefore);
            }
            System.out.println("KG2c preuve : connexions HTTPS à l'edge = " + edge.connections() + ", AS_REQ au KDC = " + asReqsBefore
                    + ", TGS_REQ = " + count(kdcLog, "TGS_REQ") + ", kinit par le proxyId de B : code " + refused.exit()
                    + ", adresse demandée pour le KDC de B : " + asksForB + " fois");
        } finally {
            docker(List.of("rm", "-f", name));
        }
    }

    private static int count(String text, String word) {
        int n = 0;
        for (int i = text.indexOf(word); i >= 0; i = text.indexOf(word, i + 1)) {
            n++;
        }
        return n;
    }

    private static X509Certificate certificate(String pem) throws Exception {
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
    }
}
