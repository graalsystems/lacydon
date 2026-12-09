package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.iam.adapter.RemoteUserRegistryAdapter;
import graal.systems.system.ManagedKdc;
import graal.systems.system.ManagedKdcPrincipal;
import graal.systems.system.KdcProxyMessage;
import graal.systems.system.adapter.KerberosUserDirectoryAdapter;
import graal.systems.system.adapter.ManagedKdcSchedulerAdapter;
import graal.systems.system.domain.ManagedKdcManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;

/**
 * Lot DK1 (ADR 0125) dans le VRAI graal-api (base, Liquibase, SCIM, RBAC, contrat) : une personne provisionnée par SCIM a
 * son principal d'utilisateur AVANT tout {@code graal kinit} ; {@code active: false} le révoque (raison {@code directory},
 * visible en lecture admin) et {@code active: true} le rétablit ; une révocation de l'administrateur reste ; deux personnes
 * dont les noms se rejoignent : la première garde le nom, l'autre est nommée dans {@code GET /kerberos/kdc}
 * ({@code user_sync.issues}) ; un {@code DELETE} SCIM révoque ; un seul patch du Deployment par tour. Keycloak est le realm
 * en mémoire de {@link ScimContextTest} ; l'ordonnanceur Kubernetes est simulé (il note les listes patchées). Le tour est
 * appelé directement ({@code graal.kerberos.kdc.user-sync.enabled=false} dans le harnais).
 */
class ManagedKdcUserSyncContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String KDC_ID = "kdc-dk1-" + UUID.randomUUID().toString().substring(0, 8);
    static final String SECRET_ID = "kdc-root-dk1-" + UUID.randomUUID().toString().substring(0, 8);
    static final String REALM = "C7-DK1.GRAAL";
    static final String ENTRA = "c7-idp-entra-dk1";
    static final MediaType SCIM = MediaType.parseMediaType("application/scim+json");
    static final String PATCH_OP = "\"schemas\":[\"urn:ietf:params:scim:api:messages:2.0:PatchOp\"]";
    static final JsonMapper JSON = JsonMapper.builder().build();

    @MockitoBean
    RemoteUserRegistryAdapter keycloak;

    @MockitoBean
    ManagedKdcSchedulerAdapter scheduler;

    /**
     * Revue de DK1 (2026-12-06) : the name of a principal created in advance is the user name of the KEYCLOAK account. The
     * realm here is the SCIM test's fake one; the users seeded by FullContext (not in it) answer with their record's name,
     * as their Keycloak account would.
     */
    @MockitoBean
    KerberosUserDirectoryAdapter accounts;

    final java.util.concurrent.atomic.AtomicBoolean patchFails = new java.util.concurrent.atomic.AtomicBoolean();

    @Autowired
    ManagedKdcManager manager;

    final ScimContextTest.FakeRealm realm = new ScimContextTest.FakeRealm();
    /** Every list patched on the Deployment of the KDC, as entries. */
    final List<String> patches = new CopyOnWriteArrayList<>();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql(
                "insert into s_iam.identity_provider(id, tenant_id, type, name, client_id, client_secret, created, updated) values "
                        + "('" + ENTRA + "', '" + TENANT_A + "', 'microsoft', 'Entra', 'client', 'secret-de-test', now(), now()) on conflict do nothing",
                "delete from s_system.kerberos_kdc where tenant_id = '" + TENANT_A + "'",
                "delete from s_system.kerberos_principal where tenant_id = '" + TENANT_A + "'",
                "delete from s_system.kerberos_user_binding where tenant_id = '" + TENANT_A + "'",
                "delete from s_system.kerberos_user_issue where tenant_id = '" + TENANT_A + "'",
                "insert into s_system.secret(id, tenant_id, name, data, created, updated, labels) values ('" + SECRET_ID + "', '" + TENANT_A
                        + "', 'Root key of the managed Kerberos KDC', '" + Base64.getEncoder().encodeToString("cd".repeat(32).getBytes(StandardCharsets.US_ASCII))
                        + "', now(), now(), '{\"kerberos_kdc\":\"" + KDC_ID + "\"}') on conflict (id) do nothing",
                "insert into s_system.kerberos_kdc(id, tenant_id, infrastructure_id, realm, root_secret_id, sso_users, proxy_id, created, updated) values ('"
                        + KDC_ID + "', '" + TENANT_A + "', 'infra-dk1', '" + REALM + "', '" + SECRET_ID + "', true, '" + "d1".repeat(16) + "', now(), now())");
        this.realm.wire(this.keycloak);
        Mockito.when(this.accounts.accounts(any(), any())).thenAnswer(inv -> {
            java.util.Map<String, KerberosUserDirectoryAdapter.Account> found = new java.util.LinkedHashMap<>();
            for (String subject : (java.util.Collection<String>) inv.getArgument(1)) {
                graal.systems.core.User account = this.realm.accounts.get(subject);
                String username = account != null ? account.getUsername()
                        : FullContext.queryString("select username from s_iam.\"user\" where remote_user_id = '" + subject + "' limit 1");
                if (username != null) {
                    found.put(subject, new KerberosUserDirectoryAdapter.Account(username, !Boolean.FALSE.equals(this.realm.enabled.get(subject)), false));
                }
            }
            return Mono.just(found);
        });
        Mockito.when(this.scheduler.unavailable()).thenReturn(null);
        Mockito.when(this.scheduler.describe(any(), any())).thenAnswer(inv -> {
            ManagedKdc kdc = inv.getArgument(1);
            kdc.setHost("kdc-dk1.ns.svc.cluster.local");
            kdc.setState(ManagedKdc.RUNNING);
            return Mono.just(kdc);
        });
        Mockito.when(this.scheduler.updatePrincipals(any(), any(), anyList())).thenAnswer(inv -> {
            if (this.patchFails.get()) {
                return Mono.error(new IllegalStateException("apiserver muet"));
            }
            ManagedKdc kdc = inv.getArgument(1);
            List<ManagedKdcPrincipal> list = inv.getArgument(2);
            this.patches.add(list.stream().filter(p -> kdc.isSsoUsers() || !ManagedKdcPrincipal.USER.equals(p.getKind()))
                    .map(ManagedKdcPrincipal::entry).sorted().collect(Collectors.joining(" ")));
            return Mono.empty();
        });
        Mockito.when(this.scheduler.awaitPrincipals(any(), any(), anyList(), any())).thenReturn(Mono.just(true));
    }

    @AfterEach
    void clean() {
        this.patchFails.set(false);
        FullContext.sql(
                "delete from s_system.kerberos_user_issue where tenant_id = '" + TENANT_A + "'",
                "delete from s_system.kerberos_principal where tenant_id = '" + TENANT_A + "'",
                "delete from s_system.kerberos_kdc where tenant_id = '" + TENANT_A + "'",
                "delete from s_system.kerberos_user_binding where tenant_id = '" + TENANT_A + "'",
                "delete from s_system.secret where id = '" + SECRET_ID + "'",
                "delete from s_iam.\"user\" where tenant_id = '" + TENANT_A + "' and origin = 'scim'",
                "delete from s_iam.scim_configuration",
                "delete from s_iam.identity_provider where id = '" + ENTRA + "'");
    }

    private EntityExchangeResult<String> admin(HttpMethod method, String uri, String body) {
        WebTestClient.RequestBodySpec spec = this.client.method(method).uri(uri).accept(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .header("X-Tenant", TENANT_A);
        return (body == null ? spec : spec.contentType(MediaType.APPLICATION_JSON).bodyValue(body)).exchange().expectBody(String.class).returnResult();
    }

    private String arm() {
        assertThat(admin(HttpMethod.PUT, "/api/v1/scim/configuration", "{\"identity_provider_id\":\"" + ENTRA + "\"}").getStatus().value()).isEqualTo(200);
        return JSON.readTree(admin(HttpMethod.POST, "/api/v1/scim/configuration/token", null).getResponseBody()).get("token").asString();
    }

    private EntityExchangeResult<String> scim(HttpMethod method, String path, String armed, String body) {
        WebTestClient.RequestBodySpec spec = this.client.method(method).uri("/api/v1/scim/v2/" + TENANT_A + path).accept(SCIM)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + armed);
        return (body == null ? spec : spec.contentType(SCIM).bodyValue(body)).exchange().expectBody(String.class).returnResult();
    }

    private String provision(String armed, String userName, String objectId) {
        EntityExchangeResult<String> created = scim(HttpMethod.POST, "/Users", armed,
                "{\"schemas\":[\"urn:ietf:params:scim:schemas:core:2.0:User\"],\"externalId\":\"" + objectId + "\",\"userName\":\"" + userName
                        + "\",\"active\":true,\"name\":{\"givenName\":\"Ada\",\"familyName\":\"Lovelace\"},"
                        + "\"emails\":[{\"primary\":true,\"type\":\"work\",\"value\":\"" + objectId + "@dk1.test\"}]}");
        assertThat(created.getStatus().value()).as("POST /Users : %s", created.getResponseBody()).isEqualTo(201);
        return JSON.readTree(created.getResponseBody()).get("id").asString();
    }

    private void active(String armed, String id, boolean active) {
        EntityExchangeResult<String> r = scim(HttpMethod.PATCH, "/Users/" + id, armed,
                "{" + PATCH_OP + ",\"Operations\":[{\"op\":\"Replace\",\"path\":\"active\",\"value\":\"" + (active ? "True" : "False") + "\"}]}");
        assertThat(r.getStatus().value()).as("%s", r.getResponseBody()).isEqualTo(200);
    }

    private String subjectOf(String userId) {
        return FullContext.queryString("select remote_user_id from s_iam.\"user\" where id = '" + userId + "'");
    }

    private String principalRow(String subject) {
        return FullContext.queryString("select name || '|' || retired::text || '|' || coalesce(retired_reason, '') from s_system.kerberos_principal"
                + " where kdc_id = '" + KDC_ID + "' and user_subject = '" + subject + "'");
    }

    private List<String> sync() {
        return this.manager.syncDirectoryUsers().block(Duration.ofSeconds(60));
    }

    private JsonNode principals() {
        EntityExchangeResult<String> r = admin(HttpMethod.GET, "/api/v1/kerberos/kdc/principals?include_retired=true", null);
        assertThat(r.getStatus().value()).as("%s", r.getResponseBody()).isEqualTo(200);
        return JSON.readTree(r.getResponseBody());
    }

    private JsonNode principalView(String subject) {
        for (JsonNode p : principals()) {
            if (p.has("user_subject") && subject.equals(p.get("user_subject").asString())) {
                return p;
            }
        }
        return null;
    }

    @Test
    @DisplayName("DK1 : SCIM POST → principal AVANT tout kinit (un patch) ; active false → révoqué « directory » (lu par l'admin) ; active true → rétabli ; révocation de l'admin gardée ; conflit nommé dans GET /kerberos/kdc ; DELETE SCIM → révoqué")
    void scimDrivesThePrincipals() {
        String armed = arm();
        String ada = provision(armed, "dk1.ada@acme.test", "oid-ada");
        String adaSub = subjectOf(ada);
        assertThat(principalRow(adaSub)).as("aucun principal avant le tour").isNull();

        List<String> round = sync();
        assertThat(round).singleElement().satisfies(r -> assertThat(r).startsWith(TENANT_A + ": +"));
        assertThat(principalRow(adaSub)).isEqualTo("dk1.ada-acme.test|false|");
        assertThat(this.patches).as("un seul patch pour le tour").hasSize(1);
        assertThat(this.patches.getLast()).contains("dk1.ada-acme.test:1:sso").contains("alice:1:sso");
        assertThat(FullContext.queryString("select name from s_system.kerberos_user_binding where tenant_id = '" + TENANT_A
                + "' and user_subject = '" + adaSub + "'")).isEqualTo("dk1.ada-acme.test");
        JsonNode kdc = JSON.readTree(admin(HttpMethod.GET, "/api/v1/kerberos/kdc", null).getResponseBody());
        assertThat(kdc.get("user_sync").get("synced_at").asString()).isNotBlank();
        assertThat(kdc.get("user_sync").toString()).as("ada est publiée").doesNotContain(ada);
        assertThat(sync()).isNotEmpty();
        assertThat(this.patches).as("second tour sans changement : aucun patch").hasSize(1);

        // Désactivation par l'annuaire du client.
        active(armed, ada, false);
        sync();
        assertThat(principalRow(adaSub)).isEqualTo("dk1.ada-acme.test|true|directory");
        assertThat(this.patches).hasSize(2);
        assertThat(this.patches.getLast()).doesNotContain("dk1.ada-acme.test");
        JsonNode revoked = principalView(adaSub);
        assertThat(revoked.get("retired").asBoolean()).isTrue();
        assertThat(revoked.get("revoked_by").asString()).isEqualTo("directory");

        // Réactivation : le même nom revient.
        active(armed, ada, true);
        sync();
        assertThat(principalRow(adaSub)).isEqualTo("dk1.ada-acme.test|false|");
        assertThat(this.patches).hasSize(3);
        assertThat(this.patches.getLast()).contains("dk1.ada-acme.test:1:sso");
        assertThat(principalView(adaSub).has("revoked_by")).as("actif : pas de revoked_by").isFalse();

        // Révocation par l'administrateur : désactiver puis réactiver ne la défait pas.
        String principalId = principalView(adaSub).get("id").asString();
        assertThat(admin(HttpMethod.DELETE, "/api/v1/kerberos/kdc/principals/" + principalId, null).getStatus().value()).isEqualTo(204);
        assertThat(principalView(adaSub).get("revoked_by").asString()).isEqualTo("admin");
        active(armed, ada, false);
        sync();
        active(armed, ada, true);
        sync();
        assertThat(principalRow(adaSub)).isEqualTo("dk1.ada-acme.test|true|admin");

        // Deux personnes dont les noms se rejoignent : la première garde le nom, l'autre est NOMMÉE.
        String first = provision(armed, "dk1.x@acme.test", "oid-x1");
        String second = provision(armed, "dk1.x-acme.test", "oid-x2");
        int before = this.patches.size();
        sync();
        assertThat(this.patches).hasSize(before + 1);
        assertThat(principalRow(subjectOf(first))).isEqualTo("dk1.x-acme.test|false|");
        assertThat(principalRow(subjectOf(second))).isNull();
        kdc = JSON.readTree(admin(HttpMethod.GET, "/api/v1/kerberos/kdc", null).getResponseBody());
        List<String> issues = new ArrayList<>();
        kdc.get("user_sync").get("issues").forEach(i -> issues.add(i.get("user_id").asString() + "|" + i.get("name").asString() + "|" + i.get("reason").asString()));
        // (D'autres utilisateurs du locataire A, semés par d'autres tests, peuvent y figurer : seuls ces deux-là comptent.)
        assertThat(issues).contains(second + "|dk1.x-acme.test|name_taken").noneMatch(i -> i.startsWith(first + "|"));
        assertThat(kdc.toString()).as("jamais le sub d'une personne").doesNotContain(subjectOf(second));

        // Suppression SCIM : révoqué (directory).
        assertThat(scim(HttpMethod.DELETE, "/Users/" + first, armed, null).getStatus().value()).isEqualTo(204);
        String firstSub = FullContext.queryString("select user_subject from s_system.kerberos_principal where kdc_id = '" + KDC_ID
                + "' and name = 'dk1.x-acme.test'");
        sync();
        assertThat(principalRow(firstSub)).isEqualTo("dk1.x-acme.test|true|directory");
        assertThat(principalRow(subjectOf(second))).as("le nom reste figé au premier").isNull();
    }

    private String column(String column, String subject) {
        return FullContext.queryString("select " + column + " from s_system.kerberos_principal where kdc_id = '" + KDC_ID
                + "' and user_subject = '" + subject + "'");
    }

    private int relay(String proxyId, byte[] body) {
        return this.client.post().uri("/api/v1/kerberos/kdcproxy/" + proxyId).contentType(MediaType.parseMediaType("application/kerberos"))
                .header("X-Real-IP", "192.0.2." + (1 + (int) (Math.random() * 200)))
                .bodyValue(body).exchange().expectBody(byte[].class).returnResult().getStatus().value();
    }

    @Test
    @DisplayName("revue de DK1 sur la VRAIE base : DELETE admin d'un révoqué « directory » → 204 et raison admin (le déverrouillage ne le rétablit pas) ; proxyId PAR UTILISATEUR renouvelé à la révocation et au rétablissement, l'ancien → 404 ; patch raté → marque « à pousser » en base, poussée au tour suivant ; « depuis » d'un conflit gardé (diff)")
    void reviewOfDk1OnTheRealDatabase() {
        String armed = arm();
        String bea = provision(armed, "dk1.bea@acme.test", "oid-bea");
        String beaSub = subjectOf(bea);
        sync();
        String first = column("proxy_id", beaSub);
        assertThat(first).matches("^[0-9a-f]{32}$");

        // Revoked by the directory: its proxyId renewed; the former one → the uniform 404 of the relay.
        active(armed, bea, false);
        sync();
        assertThat(principalRow(beaSub)).isEqualTo("dk1.bea-acme.test|true|directory");
        String revoked = column("proxy_id", beaSub);
        assertThat(revoked).matches("^[0-9a-f]{32}$").isNotEqualTo(first);
        Mockito.when(this.scheduler.relayAddress(any(), any())).thenReturn(Mono.empty());
        assertThat(relay(first, KdcProxyMessage.encodeRequest(KdcProxyMessage.encodeAsReq("dk1.bea-acme.test", REALM), REALM))).isEqualTo(404);
        assertThat(relay(revoked, KdcProxyMessage.encodeRequest(KdcProxyMessage.encodeAsReq("dk1.bea-acme.test", REALM), REALM))).isEqualTo(404);

        // BLOQUANT : the administrator's DELETE of the principal ALREADY revoked by the directory: 204, reason admin.
        String id = principalView(beaSub).get("id").asString();
        int patches = this.patches.size();
        assertThat(admin(HttpMethod.DELETE, "/api/v1/kerberos/kdc/principals/" + id, null).getStatus().value()).isEqualTo(204);
        assertThat(principalRow(beaSub)).isEqualTo("dk1.bea-acme.test|true|admin");
        assertThat(this.patches).as("déjà hors du KDC").hasSize(patches);
        active(armed, bea, true);
        sync();
        assertThat(principalRow(beaSub)).as("le déverrouillage ne défait pas la révocation de l'administrateur").isEqualTo("dk1.bea-acme.test|true|admin");
        assertThat(admin(HttpMethod.POST, "/api/v1/kerberos/kdc/principals/" + id + "/restore", null).getStatus().value()).isEqualTo(200);
        String restored = column("proxy_id", beaSub);
        assertThat(restored).isNotEqualTo(first).isNotEqualTo(revoked);

        // A refused patch: the KDC is « to push » IN THE DATABASE; the next round pushes it and clears the mark.
        this.patchFails.set(true);
        String cleo = provision(armed, "dk1.cleo@acme.test", "oid-cleo");
        sync();
        assertThat(FullContext.queryString("select principals_pending_since is not null from s_system.kerberos_kdc where id = '" + KDC_ID + "'"))
                .isEqualTo("t");
        this.patchFails.set(false);
        patches = this.patches.size();
        sync();
        assertThat(this.patches).hasSize(patches + 1);
        assertThat(this.patches.getLast()).contains("dk1.cleo-acme.test:1:sso");
        assertThat(FullContext.queryString("select principals_pending_since is null from s_system.kerberos_kdc where id = '" + KDC_ID + "'"))
                .isEqualTo("t");
        assertThat(column("proxy_id", subjectOf(cleo))).matches("^[0-9a-f]{32}$").isNotEqualTo(restored);

        // A conflict: its row is written once, its « since » kept by the next rounds (a diff, not delete-insert).
        String second = provision(armed, "dk1.cleo-acme.test", "oid-cleo-2");
        sync();
        String since = FullContext.queryString("select since::text from s_system.kerberos_user_issue where kdc_id = '" + KDC_ID
                + "' and user_id = '" + second + "'");
        assertThat(since).isNotNull();
        String ctid = FullContext.queryString("select ctid::text from s_system.kerberos_user_issue where kdc_id = '" + KDC_ID + "' and user_id = '" + second + "'");
        sync();
        assertThat(FullContext.queryString("select since::text from s_system.kerberos_user_issue where kdc_id = '" + KDC_ID
                + "' and user_id = '" + second + "'")).isEqualTo(since);
        assertThat(FullContext.queryString("select ctid::text from s_system.kerberos_user_issue where kdc_id = '" + KDC_ID + "' and user_id = '" + second + "'"))
                .as("la ligne n'est pas réécrite").isEqualTo(ctid);
    }

    @Autowired
    graal.systems.system.adapter.ManagedKdcRepositoryAdapter kdcRepository;

    @Test
    @DisplayName("seconde revue de DK1 sur la VRAIE base : date butoir de l'ancien proxyId du KDC (défaut de colonne = maintenant + 12 h), lookup à l'horloge de PostgreSQL, retiré (NULL) par le tour passé la date ; marque « à pousser » à l'horloge de la base")
    void formerKdcProxyIdDeadlineOnTheRealDatabase() {
        String former = "d1".repeat(16);
        assertThat(FullContext.queryString("select proxy_id_until between now() + interval '11 hours 59 minutes' and now() + interval '12 hours 1 minute'"
                + " from s_system.kerberos_kdc where id = '" + KDC_ID + "'")).as("défaut de la colonne").isEqualTo("t");
        assertThat(this.kdcRepository.findKdcByProxyId(former).block()).isNotNull();
        sync();
        assertThat(FullContext.queryString("select proxy_id from s_system.kerberos_kdc where id = '" + KDC_ID + "'"))
                .as("avant la date, la clé reste").isEqualTo(former);

        // The deadline passed (by the database's clock).
        FullContext.queryString("with u as (update s_system.kerberos_kdc set proxy_id_until = now() - interval '1 second' where id = '"
                + KDC_ID + "' returning 1) select count(*) from u");
        assertThat(this.kdcRepository.findKdcByProxyId(former).block()).as("passé la date : plus servie").isNull();
        assertThat(this.kdcRepository.findKdcByProxyIdIgnoringDeadline(former).block()).as("mode keep").isNotNull();
        sync();
        assertThat(FullContext.queryString("select coalesce(proxy_id, 'NULL') || '|' || coalesce(proxy_id_until::text, 'NULL')"
                + " from s_system.kerberos_kdc where id = '" + KDC_ID + "'")).isEqualTo("NULL|NULL");

        // The « to push » mark and the horizon of a patch: both by the clock of PostgreSQL.
        java.time.Instant before = this.kdcRepository.databaseNow().block();
        this.kdcRepository.markPrincipalsPending(TENANT_A, KDC_ID).block();
        java.time.Instant mark = java.time.Instant.parse(FullContext.queryString("select to_char(principals_pending_since at time zone 'UTC',"
                + " 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"') from s_system.kerberos_kdc where id = '" + KDC_ID + "'"));
        assertThat(mark).isAfter(before);
        this.kdcRepository.clearPrincipalsPending(TENANT_A, KDC_ID, before).block();
        assertThat(FullContext.queryString("select principals_pending_since is not null from s_system.kerberos_kdc where id = '" + KDC_ID + "'"))
                .as("une marque posée après l'horizon du patch reste").isEqualTo("t");
        this.kdcRepository.clearPrincipalsPending(TENANT_A, KDC_ID, this.kdcRepository.databaseNow().block()).block();
        assertThat(FullContext.queryString("select principals_pending_since is null from s_system.kerberos_kdc where id = '" + KDC_ID + "'"))
                .isEqualTo("t");
    }
}
