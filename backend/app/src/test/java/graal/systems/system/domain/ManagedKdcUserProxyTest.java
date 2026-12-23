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
 * Security review of DK1 (2026-12-06), enumeration: one KKDCP relay {@code proxyId} PER USER. The relay finds
 * the ACTIVE principal of this {@code proxyId}, then its KDC; an AS-REQ must name THIS principal ({@code cname}
 * read from the DER), otherwise the same 404 as everything else, without reaching the KDC; a TGS-REQ passes.
 * Renewed on revocation and restoration: an old {@code proxyId} no longer leads anywhere. The {@code proxyId}
 * of a KDC now relays TGS-REQs only. Order without oracle and uniform 404 unchanged; rates per user then per KDC.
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
            assertThat(e.getError().getMessage()).as("the 404 body is the same for everyone").isEqualTo(
                    graal.systems.system.StandardErrorCodes.KERBEROS_KDC_PROXY_NOT_FOUND.getError().getMessage());
            return "404";
        } catch (InternalException e) {
            return e.getError().getCode();
        }
        return "200";
    }

    @Test
    @DisplayName("their own proxyId: the AS-REQ for THEIR name is relayed to THEIR KDC; a TGS-REQ too")
    void theUsersOwnProxyIdReachesItsKdc() {
        ManagedKdcPrincipal alice = user(this.a, "alice");
        assertThat(code(() -> relay(alice.getProxyId(), asReq("alice", "A.GRAAL", "A.GRAAL")))).isEqualTo("200");
        assertThat(code(() -> relay(alice.getProxyId(), tgsReq("A.GRAAL")))).isEqualTo("200");
        assertThat(this.contacted).containsExactly("kdc-kdc-a", "kdc-kdc-a");
    }

    @Test
    @DisplayName("an AS-REQ for ANOTHER name through their proxyId: uniform 404, the KDC is never contacted (no more enumeration) — other person, two components, other realm, without cname, misread")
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
    @DisplayName("revocation → the old proxyId: 404; restoration → a NEW proxyId, the old one and that of the revocation: 404")
    void revokedAndRestoredRenewTheProxyId() {
        ManagedKdcPrincipal alice = user(this.a, "alice");
        String first = alice.getProxyId();
        assertThat(code(() -> relay(first, asReq("alice", "A.GRAAL", "A.GRAAL")))).isEqualTo("200");
        this.repository.revokeUserPrincipal("tenant-a", "kdc-a", alice.getId(), ManagedKdcPrincipal.REVOKED_BY_DIRECTORY).block();
        String whileRevoked = this.repository.bySubject("sub-alice").getProxyId();
        assertThat(whileRevoked).isNotEqualTo(first);
        assertThat(code(() -> relay(first, asReq("alice", "A.GRAAL", "A.GRAAL")))).isEqualTo("404");
        assertThat(code(() -> relay(first, tgsReq("A.GRAAL")))).as("nor a TGS-REQ").isEqualTo("404");
        assertThat(code(() -> relay(whileRevoked, asReq("alice", "A.GRAAL", "A.GRAAL")))).as("a revoked principal has no proxyId served").isEqualTo("404");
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
    @DisplayName("isolation: carol's proxyId (tenant B) only reaches B's KDC; sso_users false: 404")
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
    @DisplayName("the KDC's proxyId (KG2c, still in the older krb5.conf files): TGS-REQ only — no AS-REQ, whatever the name")
    void theFormerKdcProxyIdIsTgsOnly() {
        user(this.a, "alice");
        assertThat(code(() -> relay(KDC_PROXY_A, asReq("alice", "A.GRAAL", "A.GRAAL")))).isEqualTo("404");
        assertThat(code(() -> relay(KDC_PROXY_A, asReq("nobody", "A.GRAAL", "A.GRAAL")))).isEqualTo("404");
        assertThat(this.contacted).isEmpty();
        assertThat(code(() -> relay(KDC_PROXY_A, tgsReq("A.GRAAL")))).isEqualTo("200");
        assertThat(this.contacted).containsExactly("kdc-kdc-a");
    }

    @Test
    @DisplayName("rate limits: per user proxyId (5 here), then per KDC all users together (8 here); an AS-REQ for another name counts only among the unknown ones (second review, no. 5)")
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
                .as("the unknown ones' budget, exhausted").isInstanceOf(TooManyRequestsException.class);
        assertThat(code(() -> relay(alice.getProxyId(), tgsReq("A.GRAAL")))).as("alice's 5th request").isEqualTo("200");
        assertThatThrownBy(() -> relay(alice.getProxyId(), tgsReq("A.GRAAL"))).isInstanceOf(TooManyRequestsException.class);
        // The KDC: 5 used by alice (the 6th was refused before it), 3 left for bob.
        for (int i = 0; i < 3; i++) {
            assertThat(code(() -> relay(bob.getProxyId(), tgsReq("A.GRAAL")))).isEqualTo("200");
        }
        assertThatThrownBy(() -> relay(bob.getProxyId(), tgsReq("A.GRAAL"))).isInstanceOf(TooManyRequestsException.class);
    }

    @Test
    @DisplayName("second review, no. 1: the KDC's old proxyId has ITS own budget (3 here), outside the KDC's; its TGS-REQs no longer exhaust the users' budget")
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
    @DisplayName("second review, no. 1: cutoff date of the KDC's old proxyId; once passed, 404 (database clock), then the key is removed (NULL)")
    void theFormerKdcProxyIdStopsAtItsDeadline() {
        assertThat(code(() -> relay(KDC_PROXY_A, tgsReq("A.GRAAL")))).isEqualTo("200");
        // The database is 13 h later (the deadline is 12 h after the migration).
        this.repository.databaseOffset = java.time.Duration.ofHours(13);
        assertThat(code(() -> relay(KDC_PROXY_A, tgsReq("A.GRAAL")))).as("past the cutoff date").isEqualTo("404");
        assertThat(this.repository.kdc("tenant-a").getProxyId()).as("not removed yet: only the relay ignores it").isEqualTo(KDC_PROXY_A);
        assertThat(this.repository.retireFormerKdcProxyIds().block()).isEqualTo(2L);
        assertThat(this.repository.kdc("tenant-a").getProxyId()).isNull();
        assertThat(this.repository.kdc("tenant-a").getProxyIdUntil()).isNull();
        assertThat(code(() -> relay(KDC_PROXY_A, tgsReq("A.GRAAL")))).isEqualTo("404");
        assertThat(this.contacted).hasSize(1);
    }

    @Test
    @DisplayName("second review, no. 1: former-kdc-key = keep (Windows workstations of a trusting AD) — the cutoff date is ignored, TGS-REQ only, own budget; unknown value refused")
    void theFormerKdcProxyIdIsKeptOnDemand() {
        this.manager.setFormerKdcKey("keep");
        this.repository.databaseOffset = java.time.Duration.ofHours(13);
        assertThat(code(() -> relay(KDC_PROXY_A, tgsReq("A.GRAAL")))).as("cutoff date passed, kept").isEqualTo("200");
        assertThat(code(() -> relay(KDC_PROXY_A, asReq("alice", "A.GRAAL", "A.GRAAL")))).as("never an AS-REQ").isEqualTo("404");
        this.manager.setFormerKdcKey("deadline");
        assertThat(code(() -> relay(KDC_PROXY_A, tgsReq("A.GRAAL")))).isEqualTo("404");
        assertThatThrownBy(() -> this.manager.setFormerKdcKey("always")).isInstanceOf(IllegalArgumentException.class);
        assertThat(this.contacted).containsExactly("kdc-kdc-a");
    }

    @Test
    @DisplayName("second review, no. 2: a FAST-armored AS-REQ (padata 136) through the user's proxyId, even for THEIR name: uniform 404, the KDC is never contacted; other padata pass")
    void aFastArmoredAsReqIsTheUniform404() {
        ManagedKdcPrincipal alice = user(this.a, "alice");
        byte[] fast = KdcProxyMessage.encodeRequest(KdcProxyMessage.encodeAsReq("alice", "A.GRAAL", 128, 136), "A.GRAAL");
        assertThat(KdcProxyMessage.decode(fast).asReq()).isTrue();
        assertThat(KdcProxyMessage.decode(fast).asReqClient()).as("FAST: no readable client").isEmpty();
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
    @DisplayName("KdcProxyMessage: cname and realm read from an AS-REQ (ours, and a real one from MIT 1.21 with PA-DATA); nothing for a TGS-REQ or an unreadable AS-REQ")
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
        assertThat(KdcProxyMessage.decode(KdcProxyMessage.encodeRequest(withPaData(KdcProxyMessage.encodeAsReq("alice", "EXAMPLE.GRAAL")), "EXAMPLE.GRAAL"))
                .asReqClient()).hasValueSatisfying(c -> assertThat(c.is("alice", "EXAMPLE.GRAAL")).isTrue());
    }

    /** {@code framed} (our AS-REQ) with a PA-DATA sequence (PA-PAC-REQUEST, type 128) inserted before {@code req-body} [4]. */
    static byte[] withPaData(byte[] framed) {
        byte[] message = java.util.Arrays.copyOfRange(framed, 4, framed.length);
        // 6a L 30 L | a1 .. a2 .. | a4 ...
        int seq = 2 + lengthBytes(message, 1);
        int body = seq + 2 + lengthBytes(message, seq + 1);
        int fields = body;
        int reqBody = fields;
        while ((message[reqBody] & 0xFF) != 0xA4) {
            reqBody += 2 + lengthBytes(message, reqBody + 1) + length(message, reqBody + 1);
        }
        byte[] paData = der(0xA3, der(0x30, der(0x30, concat(der(0xA1, der(0x02, new byte[]{0, (byte) 0x80})),
                der(0xA2, der(0x04, der(0x30, der(0xA0, der(0x01, new byte[]{(byte) 0xFF})))))))));
        byte[] inner = concat(concat(java.util.Arrays.copyOfRange(message, body, reqBody), paData), java.util.Arrays.copyOfRange(message, reqBody, message.length));
        return KdcProxyMessage.frame(der(0x6A, der(0x30, inner)));
    }

    private static int lengthBytes(byte[] der, int at) {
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
