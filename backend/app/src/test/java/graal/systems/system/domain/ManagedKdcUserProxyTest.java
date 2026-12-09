package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.NothingWrittenException;
import graal.systems.core.Tenant;
import graal.systems.core.TooManyRequestsException;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.KdcProxyMessage;
import graal.systems.system.KdcRateLimits;
import graal.systems.system.ManagedKdc;
import graal.systems.system.ManagedKdcPrincipal;
import graal.systems.system.adapter.ManagedKdcRelayAdapter;
import graal.systems.system.adapter.ManagedKdcSchedulerAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;

/**
 * Revue sécurité de DK1 (2026-12-06), énumération : un {@code proxyId} du relais KKDCP PAR UTILISATEUR. Le relais retrouve le
 * principal ACTIF de ce {@code proxyId}, puis son KDC ; un AS-REQ doit nommer CE principal ({@code cname} lu dans le DER),
 * sinon le même 404 que tout le reste, sans joindre le KDC ; un TGS-REQ passe. Renouvelé à la révocation et au
 * rétablissement : un ancien {@code proxyId} ne mène plus à rien. Le {@code proxyId} d'un KDC ne relaie plus que des TGS-REQ.
 * Ordre sans oracle et 404 uniforme inchangés ; débits par utilisateur puis par KDC.
 */
class ManagedKdcUserProxyTest {

    static final String KDC_PROXY_A = "a".repeat(32);

    private InMemoryManagedKdcRepository repository;
    private ManagedKdcSchedulerAdapter scheduler;
    private ManagedKdcManager manager;
    private final List<String> contacted = new CopyOnWriteArrayList<>();
    private final AtomicInteger clients = new AtomicInteger();
    private ManagedKdc a;
    private ManagedKdc b;

    private static ManagedKdc kdc(String id, String tenant, String realm, String proxy) {
        ManagedKdc k = new ManagedKdc();
        k.setId(id);
        k.setTenantId(tenant);
        k.setRealm(realm);
        k.setProxyId(proxy);
        k.setProxyIdUntil(Instant.now().plus(java.time.Duration.ofHours(12)));
        k.setInfrastructureId("infra-" + tenant);
        k.setRootSecretId("secret-" + tenant);
        k.setSsoUsers(true);
        return k;
    }

    private ManagedKdcPrincipal user(ManagedKdc kdc, String name) {
        ManagedKdcPrincipal p = new ManagedKdcPrincipal();
        p.setId(UUID.randomUUID().toString());
        p.setKdcId(kdc.getId());
        p.setTenantId(kdc.getTenantId());
        p.setName(name);
        p.setKind(ManagedKdcPrincipal.USER);
        p.setUserSubject("sub-" + name);
        p.setProxyId(ManagedKdcManager.generateProxyId());
        p.setCreated(Instant.EPOCH);
        this.repository.put(p);
        return p;
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.repository = new InMemoryManagedKdcRepository();
        this.scheduler = Mockito.mock(ManagedKdcSchedulerAdapter.class);
        TenantRegistryAdapter tenants = Mockito.mock(TenantRegistryAdapter.class);
        for (String id : List.of("tenant-a", "tenant-b")) {
            Tenant t = new Tenant();
            t.setId(id);
            t.setRealm(id + "-realm");
            Mockito.when(tenants.findTenantById(id)).thenReturn(Mono.just(t));
        }
        RbacService rbac = Mockito.mock(RbacService.class);
        Mockito.when(rbac.doIfPermission(any(Tenant.class), any(Scope.class), any(Mono.class))).thenAnswer(inv -> inv.getArgument(2));
        ManagedKdcRelayAdapter relay = (host, port, framed) -> {
            this.contacted.add(host);
            return Mono.just(KdcProxyMessage.frame(("reply of " + host).getBytes()));
        };
        Mockito.when(this.scheduler.relayAddress(any(), any())).thenAnswer(inv -> {
            ManagedKdc k = inv.getArgument(1);
            return Mono.just(new ManagedKdcSchedulerAdapter.KdcAddress("kdc-" + k.getId(), 88));
        });
        this.tenants = tenants;
        this.rbac = rbac;
        this.relayAdapter = relay;
        this.manager = manager(new KdcRateLimits(30, 1000, 100, 1000, 1000));
        this.a = kdc("kdc-a", "tenant-a", "A.GRAAL", KDC_PROXY_A);
        this.b = kdc("kdc-b", "tenant-b", "B.GRAAL", "b".repeat(32));
        this.repository.put(this.a);
        this.repository.put(this.b);
    }

    private TenantRegistryAdapter tenants;
    private RbacService rbac;
    private ManagedKdcRelayAdapter relayAdapter;

    private ManagedKdcManager manager(KdcRateLimits limits) {
        return new ManagedKdcManager(this.repository, this.scheduler, Mockito.mock(SecretManagerInputPort.class), this.rbac, Instant::now, "",
                this.tenants, this.relayAdapter, null, "https://app.graal.test", limits);
    }

    private byte[] relay(String proxyId, byte[] body) {
        return this.manager.relay(proxyId, "192.0.2." + this.clients.incrementAndGet(), body).block();
    }

    private static byte[] asReq(String name, String realm, String targetDomain) {
        return KdcProxyMessage.encodeRequest(KdcProxyMessage.encodeAsReq(name, realm), targetDomain);
    }

    private static byte[] tgsReq(String targetDomain) {
        return KdcProxyMessage.encodeRequest(KdcProxyMessage.frame(new byte[]{0x6c, 1, 2}), targetDomain);
    }

    private String code(Runnable call) {
        try {
            call.run();
        } catch (NothingWrittenException e) {
            assertThat(e.getError().getCode()).isEqualTo("KERBEROS_KDC_PROXY_NOT_FOUND");
            assertThat(e.getError().getMessage()).as("le corps du 404 est le même pour tous").isEqualTo(
                    graal.systems.system.StandardErrorCodes.KERBEROS_KDC_PROXY_NOT_FOUND.getError().getMessage());
            return "404";
        } catch (InternalException e) {
            return e.getError().getCode();
        }
        return "200";
    }

    @Test
    @DisplayName("son proxyId : l'AS-REQ de SON nom est relayé vers SON KDC ; un TGS-REQ aussi")
    void theUsersOwnProxyIdReachesItsKdc() {
        ManagedKdcPrincipal alice = user(this.a, "alice");
        assertThat(code(() -> relay(alice.getProxyId(), asReq("alice", "A.GRAAL", "A.GRAAL")))).isEqualTo("200");
        assertThat(code(() -> relay(alice.getProxyId(), tgsReq("A.GRAAL")))).isEqualTo("200");
        assertThat(this.contacted).containsExactly("kdc-kdc-a", "kdc-kdc-a");
    }

    @Test
    @DisplayName("un AS-REQ d'un AUTRE nom par son proxyId : 404 uniforme, le KDC n'est jamais joint (plus d'énumération) — autre personne, deux composants, autre realm, sans cname, mal lu")
    void anAsReqForAnotherNameIsTheUniform404() {
        ManagedKdcPrincipal alice = user(this.a, "alice");
        user(this.a, "bob");
        String p = alice.getProxyId();
        for (byte[] body : List.of(asReq("bob", "A.GRAAL", "A.GRAAL"), asReq("hdfs", "A.GRAAL", "A.GRAAL"), asReq("alice/admin", "A.GRAAL", "A.GRAAL"),
                asReq("Alice", "A.GRAAL", "A.GRAAL"), asReq("alice", "B.GRAAL", "A.GRAAL"),
                KdcProxyMessage.encodeRequest(KdcProxyMessage.frame(new byte[]{0x6a, 1, 2}), "A.GRAAL"))) {
            assertThat(code(() -> relay(p, body))).isEqualTo("404");
        }
        // alice@A by alice's proxyId but toward B: 404 too.
        assertThat(code(() -> relay(p, asReq("alice", "A.GRAAL", "B.GRAAL")))).isEqualTo("404");
        assertThat(this.contacted).isEmpty();
    }

    @Test
    @DisplayName("révocation → l'ancien proxyId : 404 ; rétablissement → un NOUVEAU proxyId, l'ancien et celui de la révocation : 404")
    void revokedAndRestoredRenewTheProxyId() {
        ManagedKdcPrincipal alice = user(this.a, "alice");
        String first = alice.getProxyId();
        assertThat(code(() -> relay(first, asReq("alice", "A.GRAAL", "A.GRAAL")))).isEqualTo("200");
        this.repository.revokeUserPrincipal("tenant-a", "kdc-a", alice.getId(), ManagedKdcPrincipal.REVOKED_BY_DIRECTORY).block();
        String whileRevoked = this.repository.bySubject("sub-alice").getProxyId();
        assertThat(whileRevoked).isNotEqualTo(first);
        assertThat(code(() -> relay(first, asReq("alice", "A.GRAAL", "A.GRAAL")))).isEqualTo("404");
        assertThat(code(() -> relay(first, tgsReq("A.GRAAL")))).as("un TGS-REQ non plus").isEqualTo("404");
        assertThat(code(() -> relay(whileRevoked, asReq("alice", "A.GRAAL", "A.GRAAL")))).as("un principal révoqué n'a aucun proxyId servi").isEqualTo("404");
        this.repository.restoreUserPrincipal("tenant-a", "kdc-a", alice.getId(), 500).block();
        String restored = this.repository.bySubject("sub-alice").getProxyId();
        assertThat(restored).isNotEqualTo(first).isNotEqualTo(whileRevoked);
        assertThat(code(() -> relay(first, asReq("alice", "A.GRAAL", "A.GRAAL")))).isEqualTo("404");
        assertThat(code(() -> relay(whileRevoked, asReq("alice", "A.GRAAL", "A.GRAAL")))).isEqualTo("404");
        assertThat(code(() -> relay(restored, asReq("alice", "A.GRAAL", "A.GRAAL")))).isEqualTo("200");
        // Deleted by the administrator: renewed again.
        this.repository.deletePrincipal("tenant-a", "kdc-a", alice.getId()).block();
        assertThat(code(() -> relay(restored, asReq("alice", "A.GRAAL", "A.GRAAL")))).isEqualTo("404");
        assertThat(this.contacted).hasSize(2);
    }

    @Test
    @DisplayName("isolation : le proxyId de carol (locataire B) ne joint que le KDC de B ; sso_users faux : 404")
    void isolationAndSsoUsers() {
        ManagedKdcPrincipal carol = user(this.b, "carol");
        assertThat(code(() -> relay(carol.getProxyId(), asReq("carol", "A.GRAAL", "A.GRAAL")))).isEqualTo("404");
        assertThat(code(() -> relay(carol.getProxyId(), asReq("carol", "B.GRAAL", "B.GRAAL")))).isEqualTo("200");
        assertThat(this.contacted).containsExactly("kdc-kdc-b");
        this.b.setSsoUsers(false);
        this.repository.put(this.b);
        assertThat(code(() -> relay(carol.getProxyId(), asReq("carol", "B.GRAAL", "B.GRAAL")))).isEqualTo("404");
        assertThat(code(() -> relay(carol.getProxyId(), tgsReq("B.GRAAL")))).isEqualTo("404");
    }

    @Test
    @DisplayName("le proxyId du KDC (KG2c, encore dans les krb5.conf d'avant) : TGS-REQ seulement — aucun AS-REQ, quel que soit le nom")
    void theFormerKdcProxyIdIsTgsOnly() {
        user(this.a, "alice");
        assertThat(code(() -> relay(KDC_PROXY_A, asReq("alice", "A.GRAAL", "A.GRAAL")))).isEqualTo("404");
        assertThat(code(() -> relay(KDC_PROXY_A, asReq("nobody", "A.GRAAL", "A.GRAAL")))).isEqualTo("404");
        assertThat(this.contacted).isEmpty();
        assertThat(code(() -> relay(KDC_PROXY_A, tgsReq("A.GRAAL")))).isEqualTo("200");
        assertThat(this.contacted).containsExactly("kdc-kdc-a");
    }

    @Test
    @DisplayName("débits : par proxyId d'utilisateur (5 ici), puis par KDC tous utilisateurs ensemble (8 ici) ; un AS-REQ d'un autre nom ne compte que chez les inconnus (seconde revue, n° 5)")
    void rates() {
        // 5 per user proxyId, 8 per KDC, 3 for the unknown ones.
        this.manager = manager(new KdcRateLimits(30, 1000, 5, 8, 3));
        ManagedKdcPrincipal alice = user(this.a, "alice");
        ManagedKdcPrincipal bob = user(this.a, "bob");
        for (int i = 0; i < 4; i++) {
            assertThat(code(() -> relay(alice.getProxyId(), tgsReq("A.GRAAL")))).isEqualTo("200");
        }
        // Three AS-REQ of another name: the uniform 404, counted with the unknown ones, never in alice's budget nor the KDC's.
        for (int i = 0; i < 3; i++) {
            assertThat(code(() -> relay(alice.getProxyId(), asReq("bob", "A.GRAAL", "A.GRAAL")))).isEqualTo("404");
        }
        assertThatThrownBy(() -> relay(alice.getProxyId(), asReq("bob", "A.GRAAL", "A.GRAAL")))
                .as("le budget des inconnus, épuisé").isInstanceOf(TooManyRequestsException.class);
        assertThat(code(() -> relay(alice.getProxyId(), tgsReq("A.GRAAL")))).as("5e requête d'alice").isEqualTo("200");
        assertThatThrownBy(() -> relay(alice.getProxyId(), tgsReq("A.GRAAL"))).isInstanceOf(TooManyRequestsException.class);
        // The KDC: 5 used by alice (the 6th was refused before it), 3 left for bob.
        for (int i = 0; i < 3; i++) {
            assertThat(code(() -> relay(bob.getProxyId(), tgsReq("A.GRAAL")))).isEqualTo("200");
        }
        assertThatThrownBy(() -> relay(bob.getProxyId(), tgsReq("A.GRAAL"))).isInstanceOf(TooManyRequestsException.class);
    }

    @Test
    @DisplayName("seconde revue, n° 1 : l'ancien proxyId du KDC a SON budget (3 ici), hors de celui du KDC ; ses TGS-REQ n'épuisent plus celui des utilisateurs")
    void theFormerKdcProxyIdHasABudgetOfItsOwn() {
        // 100 per user, 4 per KDC, 3 for the former key of the KDC.
        this.manager = manager(new KdcRateLimits(30, 1000, 100, 4, 1000, 3));
        ManagedKdcPrincipal alice = user(this.a, "alice");
        for (int i = 0; i < 3; i++) {
            assertThat(code(() -> relay(KDC_PROXY_A, tgsReq("A.GRAAL")))).isEqualTo("200");
        }
        assertThatThrownBy(() -> relay(KDC_PROXY_A, tgsReq("A.GRAAL"))).isInstanceOf(TooManyRequestsException.class);
        // The KDC's budget is untouched: alice still has its 4.
        for (int i = 0; i < 4; i++) {
            assertThat(code(() -> relay(alice.getProxyId(), tgsReq("A.GRAAL")))).isEqualTo("200");
        }
        assertThatThrownBy(() -> relay(alice.getProxyId(), tgsReq("A.GRAAL"))).isInstanceOf(TooManyRequestsException.class);
        assertThat(this.contacted).hasSize(7);
    }

    @Test
    @DisplayName("seconde revue, n° 1 : date butoir de l'ancien proxyId du KDC ; passée, 404 (horloge de la base), puis la clé est retirée (NULL)")
    void theFormerKdcProxyIdStopsAtItsDeadline() {
        assertThat(code(() -> relay(KDC_PROXY_A, tgsReq("A.GRAAL")))).isEqualTo("200");
        // The database is 13 h later (the deadline is 12 h after the migration).
        this.repository.databaseOffset = java.time.Duration.ofHours(13);
        assertThat(code(() -> relay(KDC_PROXY_A, tgsReq("A.GRAAL")))).as("passé la date butoir").isEqualTo("404");
        assertThat(this.repository.kdc("tenant-a").getProxyId()).as("pas encore retirée : seul le relais l'ignore").isEqualTo(KDC_PROXY_A);
        assertThat(this.repository.retireFormerKdcProxyIds().block()).isEqualTo(2L);
        assertThat(this.repository.kdc("tenant-a").getProxyId()).isNull();
        assertThat(this.repository.kdc("tenant-a").getProxyIdUntil()).isNull();
        assertThat(code(() -> relay(KDC_PROXY_A, tgsReq("A.GRAAL")))).isEqualTo("404");
        assertThat(this.contacted).hasSize(1);
    }

    @Test
    @DisplayName("seconde revue, n° 1 : former-kdc-key = keep (postes Windows d'un AD en confiance) — la date butoir est ignorée, TGS-REQ seulement, budget propre ; valeur inconnue refusée")
    void theFormerKdcProxyIdIsKeptOnDemand() {
        this.manager.setFormerKdcKey("keep");
        this.repository.databaseOffset = java.time.Duration.ofHours(13);
        assertThat(code(() -> relay(KDC_PROXY_A, tgsReq("A.GRAAL")))).as("date butoir passée, gardée").isEqualTo("200");
        assertThat(code(() -> relay(KDC_PROXY_A, asReq("alice", "A.GRAAL", "A.GRAAL")))).as("jamais un AS-REQ").isEqualTo("404");
        this.manager.setFormerKdcKey("deadline");
        assertThat(code(() -> relay(KDC_PROXY_A, tgsReq("A.GRAAL")))).isEqualTo("404");
        assertThatThrownBy(() -> this.manager.setFormerKdcKey("toujours")).isInstanceOf(IllegalArgumentException.class);
        assertThat(this.contacted).containsExactly("kdc-kdc-a");
    }

    @Test
    @DisplayName("seconde revue, n° 2 : un AS-REQ armé par FAST (padata 136) par le proxyId de l'utilisateur, même à SON nom : 404 uniforme, le KDC n'est jamais joint ; d'autres padata passent")
    void aFastArmoredAsReqIsTheUniform404() {
        ManagedKdcPrincipal alice = user(this.a, "alice");
        byte[] fast = KdcProxyMessage.encodeRequest(KdcProxyMessage.encodeAsReq("alice", "A.GRAAL", 128, 136), "A.GRAAL");
        assertThat(KdcProxyMessage.decode(fast).asReq()).isTrue();
        assertThat(KdcProxyMessage.decode(fast).asReqClient()).as("FAST : aucun client lisible").isEmpty();
        assertThat(code(() -> relay(alice.getProxyId(), fast))).isEqualTo("404");
        assertThat(code(() -> relay(alice.getProxyId(), KdcProxyMessage.encodeRequest(
                KdcProxyMessage.encodeAsReq("alice", "A.GRAAL", 136), "A.GRAAL")))).isEqualTo("404");
        assertThat(this.contacted).isEmpty();
        // PA-PAC-REQUEST (128), PA-PK-AS-REQ (16), PA-AS-FRESHNESS (150): relayed.
        assertThat(code(() -> relay(alice.getProxyId(), KdcProxyMessage.encodeRequest(
                KdcProxyMessage.encodeAsReq("alice", "A.GRAAL", 128, 16, 150), "A.GRAAL")))).isEqualTo("200");
        assertThat(this.contacted).containsExactly("kdc-kdc-a");
    }

    @Test
    @DisplayName("KdcProxyMessage : cname et realm lus dans un AS-REQ (le nôtre, et un vrai de MIT 1.21 avec PA-DATA) ; rien pour un TGS-REQ ni un AS-REQ illisible")
    void clientNameOfAnAsReq() {
        KdcProxyMessage.Request request = KdcProxyMessage.decode(asReq("alice", "A.GRAAL", "A.GRAAL"));
        assertThat(request.asReq()).isTrue();
        assertThat(request.asReqClient()).hasValueSatisfying(c -> {
            assertThat(c.components()).containsExactly("alice");
            assertThat(c.realm()).isEqualTo("A.GRAAL");
            assertThat(c.is("alice", "A.GRAAL")).isTrue();
            assertThat(c.is("alice", "B.GRAAL")).isFalse();
        });
        assertThat(KdcProxyMessage.decode(asReq("run/p1", "A.GRAAL", "A.GRAAL")).asReqClient()).hasValueSatisfying(c ->
                assertThat(c.components()).containsExactly("run/p1"));
        assertThat(KdcProxyMessage.decode(tgsReq("A.GRAAL")).asReqClient()).isEmpty();
        assertThat(KdcProxyMessage.decode(tgsReq("A.GRAAL")).asReq()).isFalse();
        assertThat(KdcProxyMessage.decode(KdcProxyMessage.encodeRequest(KdcProxyMessage.frame(new byte[]{0x6a, 1, 2}), "A.GRAAL")).asReqClient()).isEmpty();
        // With PA-DATA before req-body (what MIT sends after PREAUTH_REQUIRED; MIT's own AS-REQ of `kinit -X` goes through
        // the relay in ManagedKdcSsoContextTest, against the real KDC image).
        assertThat(KdcProxyMessage.decode(KdcProxyMessage.encodeRequest(withPaData(KdcProxyMessage.encodeAsReq("alice", "EXEMPLE.GRAAL")), "EXEMPLE.GRAAL"))
                .asReqClient()).hasValueSatisfying(c -> assertThat(c.is("alice", "EXEMPLE.GRAAL")).isTrue());
    }

    /** {@code framed} (our AS-REQ) with a PA-DATA sequence (PA-PAC-REQUEST, type 128) inserted before {@code req-body} [4]. */
    static byte[] withPaData(byte[] framed) {
        byte[] message = java.util.Arrays.copyOfRange(framed, 4, framed.length);
        // 6a L 30 L | a1 .. a2 .. | a4 ...
        int seq = 2 + lengthOctets(message, 1);
        int body = seq + 2 + lengthOctets(message, seq + 1);
        int fields = body;
        int reqBody = fields;
        while ((message[reqBody] & 0xFF) != 0xA4) {
            reqBody += 2 + lengthOctets(message, reqBody + 1) + length(message, reqBody + 1);
        }
        byte[] paData = der(0xA3, der(0x30, der(0x30, concat(der(0xA1, der(0x02, new byte[]{0, (byte) 0x80})),
                der(0xA2, der(0x04, der(0x30, der(0xA0, der(0x01, new byte[]{(byte) 0xFF})))))))));
        byte[] inner = concat(concat(java.util.Arrays.copyOfRange(message, body, reqBody), paData), java.util.Arrays.copyOfRange(message, reqBody, message.length));
        return KdcProxyMessage.frame(der(0x6A, der(0x30, inner)));
    }

    private static int lengthOctets(byte[] der, int at) {
        int first = der[at] & 0xFF;
        return first < 0x80 ? 0 : first & 0x7F;
    }

    private static int length(byte[] der, int at) {
        int first = der[at] & 0xFF;
        if (first < 0x80) {
            return first;
        }
        int value = 0;
        for (int i = 1; i <= (first & 0x7F); i++) {
            value = (value << 8) | (der[at + i] & 0xFF);
        }
        return value;
    }

    private static byte[] der(int tag, byte[] value) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(tag);
        if (value.length < 0x80) {
            out.write(value.length);
        } else if (value.length <= 0xFF) {
            out.write(0x81);
            out.write(value.length);
        } else {
            out.write(0x82);
            out.write(value.length >>> 8);
            out.write(value.length & 0xFF);
        }
        out.writeBytes(value);
        return out.toByteArray();
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = java.util.Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
