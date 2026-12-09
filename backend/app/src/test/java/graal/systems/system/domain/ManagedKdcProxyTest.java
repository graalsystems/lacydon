package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalAuthentication;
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
import graal.systems.system.adapter.KerberosUserDirectoryAdapter;
import graal.systems.system.adapter.ManagedKdcRelayAdapter;
import graal.systems.system.adapter.ManagedKdcRepositoryAdapter;
import graal.systems.system.adapter.ManagedKdcSchedulerAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;

/**
 * Lot KG2c : le relais KKDCP dans le domaine — ordre des refus (débit, 501, 400, puis 404 UNIFORME), isolation entre
 * locataires (un {@code proxyId} ne mène qu'au Service de SON KDC, calculé par l'ordonnanceur, sous l'identité système de
 * SON locataire), puis le rétablissement d'un utilisateur révoqué et le rapprochement quotidien avec Keycloak.
 */
class ManagedKdcProxyTest {

    static final String PROXY_A = "a".repeat(32);
    static final String PROXY_B = "b".repeat(32);

    private ManagedKdcRepositoryAdapter repository;
    private ManagedKdcSchedulerAdapter scheduler;
    private TenantRegistryAdapter tenants;
    private KerberosUserDirectoryAdapter directory;
    private final List<String> contacted = new ArrayList<>();
    /** The tenant id under which the scheduler was asked for the address (the system of THAT tenant). */
    private final Map<String, String> askedAs = new ConcurrentHashMap<>();
    private ManagedKdcManager manager;
    private ManagedKdc a;
    private ManagedKdc b;

    private static ManagedKdc kdc(String id, String tenant, String realm, String proxy) {
        ManagedKdc k = new ManagedKdc();
        k.setId(id);
        k.setTenantId(tenant);
        k.setRealm(realm);
        k.setProxyId(proxy);
        k.setInfrastructureId("infra-" + tenant);
        k.setRootSecretId("secret-" + tenant);
        k.setSsoUsers(true);
        return k;
    }

    private static Tenant tenant(String id) {
        Tenant t = new Tenant();
        t.setId(id);
        t.setRealm(id + "-realm");
        return t;
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.repository = Mockito.mock(ManagedKdcRepositoryAdapter.class);
        // Lot KG3 : le verrou du patch par KDC (en base) laisse passer le travail tel quel.
        Mockito.lenient().when(this.repository.underKdcLock(Mockito.any(), Mockito.any())).thenAnswer(inv -> inv.getArgument(1));
        this.scheduler = Mockito.mock(ManagedKdcSchedulerAdapter.class);
        this.tenants = Mockito.mock(TenantRegistryAdapter.class);
        this.directory = Mockito.mock(KerberosUserDirectoryAdapter.class);
        RbacService rbac = Mockito.mock(RbacService.class);
        Mockito.when(rbac.doIfPermission(any(Tenant.class), any(Scope.class), any(Mono.class))).thenAnswer(inv -> inv.getArgument(2));
        ManagedKdcRelayAdapter relay = (host, port, framed) -> {
            this.contacted.add(host + ":" + port);
            return Mono.just(KdcProxyMessage.frame(("reply of " + host).getBytes()));
        };
        this.manager = new ManagedKdcManager(this.repository, this.scheduler, Mockito.mock(SecretManagerInputPort.class), rbac, Instant::now, "",
                this.tenants, relay, this.directory, "https://app.graal.test", new KdcRateLimits(30, 5, 10, 10));
        this.a = kdc("kdc-a", "tenant-a", "A.GRAAL", PROXY_A);
        this.b = kdc("kdc-b", "tenant-b", "B.GRAAL", PROXY_B);
        Mockito.when(this.repository.findKdcByProxyId(any())).thenReturn(Mono.empty());
        // Revue de DK1 : no user proxyId in these tests (ManagedKdcUserProxyTest has them).
        Mockito.when(this.repository.findActiveUserPrincipalByProxyId(any())).thenReturn(Mono.empty());
        Mockito.when(this.repository.findKdcByProxyId(PROXY_A)).thenAnswer(inv -> Mono.just(this.a));
        Mockito.when(this.repository.findKdcByProxyId(PROXY_B)).thenAnswer(inv -> Mono.just(this.b));
        Mockito.when(this.tenants.findTenantById("tenant-a")).thenReturn(Mono.just(tenant("tenant-a")));
        Mockito.when(this.tenants.findTenantById("tenant-b")).thenReturn(Mono.just(tenant("tenant-b")));
        Mockito.when(this.scheduler.relayAddress(any(), any())).thenAnswer(inv -> {
            Tenant t = inv.getArgument(0);
            ManagedKdc k = inv.getArgument(1);
            return ReactiveSecurityContextHolder.getContext()
                    .doOnNext(c -> this.askedAs.put(k.getId(), ((InternalAuthentication) c.getAuthentication()).getTenantId()
                            + "|" + ((InternalAuthentication) c.getAuthentication()).getType()))
                    .thenReturn(new ManagedKdcSchedulerAdapter.KdcAddress("kdc-" + k.getId() + "." + t.getId() + "-ns.svc.cluster.local", 88));
        });
    }

    /**
     * A TGS-REQ: since the review of DK1 (2026-12-06), the former proxyId of a KDC relays TGS-REQ only (an AS-REQ there is the
     * uniform 404, {@link #theFormerProxyIdOfAKdcRelaysNoAsReq()}).
     */
    private static byte[] envelope(String realm) {
        return KdcProxyMessage.encodeRequest(KdcProxyMessage.frame(new byte[]{0x6c, 1, 2}), realm);
    }

    @Test
    @DisplayName("revue de DK1 : le proxyId d'un KDC ne relaie plus AUCUN AS-REQ (le même 404 que tout le reste, rien ne joint le KDC) ; un TGS-REQ passe")
    void theFormerProxyIdOfAKdcRelaysNoAsReq() {
        byte[] asReq = KdcProxyMessage.encodeRequest(KdcProxyMessage.encodeAsReq("alice", "A.GRAAL"), "A.GRAAL");
        assertThat(code(() -> this.manager.relay(PROXY_A, "192.0.2.200", asReq).block())).isEqualTo("KERBEROS_KDC_PROXY_NOT_FOUND");
        byte[] bare = KdcProxyMessage.encodeRequest(KdcProxyMessage.frame(new byte[]{0x6a, 1, 2}), "A.GRAAL");
        assertThat(code(() -> this.manager.relay(PROXY_A, "192.0.2.201", bare).block())).isEqualTo("KERBEROS_KDC_PROXY_NOT_FOUND");
        assertThat(this.contacted).isEmpty();
        assertThat(KdcProxyMessage.decodeReply(relay(PROXY_A, "A.GRAAL"))).isNotEmpty();
        assertThat(this.contacted).hasSize(1);
    }

    private final java.util.concurrent.atomic.AtomicInteger clients = new java.util.concurrent.atomic.AtomicInteger();

    /** From a new client address each time: the rate per address is measured in {@link #order()}. */
    private byte[] relay(String proxy, String realm) {
        return this.manager.relay(proxy, "192.0.2." + this.clients.incrementAndGet(), envelope(realm)).block();
    }

    private static String code(Runnable call) {
        try {
            call.run();
        } catch (InternalException e) {
            return e.getError().getCode();
        }
        return null;
    }

    @Test
    @DisplayName("isolation : le proxyId de A ne joint que le Service du KDC de A (adresse de l'ordonnanceur, sous le système de A), celui de B celui de B")
    void eachProxyReachesItsOwnKdcOnly() {
        byte[] reply = relay(PROXY_A, "A.GRAAL");
        assertThat(KdcProxyMessage.decodeReply(reply)).isEqualTo(KdcProxyMessage.frame("reply of kdc-kdc-a.tenant-a-ns.svc.cluster.local".getBytes()));
        assertThat(this.contacted).containsExactly("kdc-kdc-a.tenant-a-ns.svc.cluster.local:88");
        assertThat(this.askedAs).containsEntry("kdc-a", "tenant-a|" + AuthenticationType.CLIENT);
        relay(PROXY_B, "B.GRAAL");
        assertThat(this.contacted).containsExactly("kdc-kdc-a.tenant-a-ns.svc.cluster.local:88", "kdc-kdc-b.tenant-b-ns.svc.cluster.local:88");
        assertThat(this.askedAs).containsEntry("kdc-b", "tenant-b|" + AuthenticationType.CLIENT);
    }

    @Test
    @DisplayName("404 UNIFORME, aucun KDC joint : proxyId inconnu, mal formé, realm d'un autre locataire, sso_users faux, KDC supprimé, infrastructure plus admise, locataire introuvable")
    void uniformRefusal() {
        List<Runnable> cases = new ArrayList<>();
        cases.add(() -> relay("c".repeat(32), "A.GRAAL"));
        cases.add(() -> relay("not-a-proxy-id", "A.GRAAL"));
        cases.add(() -> relay(PROXY_A, "B.GRAAL"));
        cases.add(() -> relay(PROXY_B, "A.GRAAL"));
        for (Runnable c : cases) {
            assertThatThrownBy(c::run).isInstanceOf(NothingWrittenException.class).hasMessageContaining("KERBEROS_KDC_PROXY_NOT_FOUND");
        }
        this.a.setSsoUsers(false);
        assertThat(code(() -> relay(PROXY_A, "A.GRAAL"))).isEqualTo("KERBEROS_KDC_PROXY_NOT_FOUND");
        this.a.setSsoUsers(true);
        Mockito.doReturn(Mono.empty()).when(this.scheduler).relayAddress(any(), eq(this.a));
        assertThat(code(() -> relay(PROXY_A, "A.GRAAL"))).isEqualTo("KERBEROS_KDC_PROXY_NOT_FOUND");
        Mockito.when(this.tenants.findTenantById("tenant-b")).thenReturn(Mono.error(new InternalException(new graal.systems.core.Error())));
        assertThat(code(() -> relay(PROXY_B, "B.GRAAL"))).isEqualTo("KERBEROS_KDC_PROXY_NOT_FOUND");
        // A row whose proxy_id is not the one asked (a case-folding database, a bug): never served.
        Mockito.when(this.repository.findKdcByProxyId("d".repeat(32))).thenReturn(Mono.just(this.a));
        assertThat(code(() -> relay("d".repeat(32), "A.GRAAL"))).isEqualTo("KERBEROS_KDC_PROXY_NOT_FOUND");
        assertThat(this.contacted).isEmpty();
    }

    @Test
    @DisplayName("ordre : enveloppe mal formée → 400 avant toute recherche (même pour un proxyId inconnu) ; fonction coupée → 501 pour tous ; débits → 429")
    void order() {
        assertThat(code(() -> this.manager.relay("c".repeat(32), "10.0.0.2", new byte[]{1, 2, 3}).block())).isEqualTo("KERBEROS_KDC_PROXY_MESSAGE_INVALID");
        assertThat(code(() -> this.manager.relay(PROXY_A, "10.0.0.2", KdcProxyMessage.encodeRequest(KdcProxyMessage.frame(new byte[]{1}), null)).block()))
                .isEqualTo("KERBEROS_KDC_PROXY_MESSAGE_INVALID");
        // 2026-11-27: a message that is neither an AS-REQ nor a TGS-REQ is an envelope refusal, the same for a known and an
        // unknown proxyId, before any lookup (no oracle).
        byte[] apReq = KdcProxyMessage.encodeRequest(KdcProxyMessage.frame(new byte[]{0x6e, 1, 2}), "A.GRAAL");
        assertThat(code(() -> this.manager.relay(PROXY_A, "10.0.0.4", apReq).block())).isEqualTo("KERBEROS_KDC_PROXY_MESSAGE_INVALID");
        assertThat(code(() -> this.manager.relay("c".repeat(32), "10.0.0.4", apReq).block())).isEqualTo("KERBEROS_KDC_PROXY_MESSAGE_INVALID");
        Mockito.verify(this.repository, Mockito.never()).findKdcByProxyId(any());
        assertThat(this.contacted).isEmpty();

        Mockito.when(this.scheduler.unavailable()).thenReturn("graal.kerberos.kdc.image is empty");
        assertThatThrownBy(() -> this.manager.relay(PROXY_A, "10.0.0.3", envelope("A.GRAAL")).block()).isInstanceOf(FeatureDisabledException.class);
        assertThatThrownBy(() -> this.manager.relay("c".repeat(32), "10.0.0.3", envelope("A.GRAAL")).block()).isInstanceOf(FeatureDisabledException.class);
        Mockito.when(this.scheduler.unavailable()).thenReturn(null);

        // 5 per client address (the 3 calls above from 10.0.0.3 count), then 429.
        for (int i = 0; i < 3; i++) {
            this.manager.relay(PROXY_B, "10.0.0.3", envelope("B.GRAAL")).block();
        }
        assertThatThrownBy(() -> this.manager.relay(PROXY_B, "10.0.0.3", envelope("B.GRAAL")).block()).isInstanceOf(TooManyRequestsException.class);
        // The UNKNOWN ids share the budget of the replica (10 here): the 11th is a 429 — and it never eats a known KDC's.
        String unknown = "e".repeat(32);
        for (int i = 0; i < 10; i++) {
            String client = "10.1.0." + i;
            assertThat(code(() -> this.manager.relay(unknown, client, envelope("A.GRAAL")).block()))
                    .isEqualTo("KERBEROS_KDC_PROXY_NOT_FOUND");
        }
        assertThatThrownBy(() -> this.manager.relay("f".repeat(32), "10.2.0.1", envelope("A.GRAAL")).block()).isInstanceOf(TooManyRequestsException.class);
        assertThat(KdcProxyMessage.decodeReply(this.manager.relay(PROXY_A, "10.2.0.2", envelope("A.GRAAL")).block())).isNotEmpty();
        // A known KDC: 10 per minute here, then 429 for it alone.
        for (int i = 0; i < 9; i++) {
            String client = "10.3.0." + i;
            this.manager.relay(PROXY_A, client, envelope("A.GRAAL")).block();
        }
        assertThatThrownBy(() -> this.manager.relay(PROXY_A, "10.4.0.1", envelope("A.GRAAL")).block()).isInstanceOf(TooManyRequestsException.class);
    }

    @Test
    @DisplayName("proxy_url : https://<public>/api/v1/kerberos/kdcproxy/<proxyId> ; URL publique http ou avec requête : absent")
    void proxyUrl() {
        assertThat(this.manager.proxyUrl(PROXY_A)).isEqualTo("https://app.graal.test/api/v1/kerberos/kdcproxy/" + PROXY_A);
        this.manager.setProxyPublicUrl("https://app.graal.test/");
        assertThat(this.manager.proxyUrl(PROXY_A)).isEqualTo("https://app.graal.test/api/v1/kerberos/kdcproxy/" + PROXY_A);
        for (String bad : List.of("http://localhost:5173", "https://app.graal.test/?x=1", "https://user@app.graal.test", "", "ftp://x")) {
            this.manager.setProxyPublicUrl(bad);
            assertThat(this.manager.proxyUrl(PROXY_A)).as(bad).isNull();
        }
        assertThat(ManagedKdcManager.generateProxyId()).matches("^[0-9a-f]{32}$").isNotEqualTo(ManagedKdcManager.generateProxyId());
    }

    // --- restore and reconciliation ----------------------------------------------------------------------------------

    private static ManagedKdcPrincipal user(String id, String name, String subject) {
        ManagedKdcPrincipal p = new ManagedKdcPrincipal();
        p.setId(id);
        p.setKdcId("kdc-a");
        p.setTenantId("tenant-a");
        p.setName(name);
        p.setKind(ManagedKdcPrincipal.USER);
        p.setUserSubject(subject);
        return p;
    }

    private void kdcServed() {
        Mockito.when(this.repository.findKdc("tenant-a")).thenReturn(Mono.just(this.a));
        Mockito.when(this.repository.findKdc("tenant-b")).thenReturn(Mono.just(this.b));
        Mockito.when(this.repository.touchKdc(any(), any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.scheduler.updatePrincipals(any(), any(), anyList())).thenReturn(Mono.empty());
    }

    @Test
    @DisplayName("rétablir : un révoqué revient (sous le plafond, KDC repatché) ; un actif est rendu tel quel ; un service : 400 ; inconnu : 404 ; plafond : 409")
    void restore() {
        kdcServed();
        ManagedKdcPrincipal carole = user("p-1", "carole", "sub-c");
        Mockito.when(this.repository.restoreUserPrincipal("tenant-a", "kdc-a", "p-1", 500)).thenReturn(Mono.just(carole));
        Mockito.when(this.repository.findPrincipals("tenant-a", "kdc-a")).thenReturn(Flux.just(carole));
        ManagedKdcPrincipal restored = this.manager.restorePrincipal(tenant("tenant-a"), "p-1").block();
        assertThat(restored.getPrincipal()).isEqualTo("carole@A.GRAAL");
        Mockito.verify(this.scheduler).updatePrincipals(any(), eq(this.a), eq(List.of(carole)));

        Mockito.when(this.repository.restoreUserPrincipal(any(), any(), any(), anyInt())).thenReturn(Mono.empty());
        Mockito.when(this.repository.findPrincipal("tenant-a", "kdc-a", "p-1")).thenReturn(Mono.just(carole));
        assertThat(this.manager.restorePrincipal(tenant("tenant-a"), "p-1").block().getName()).isEqualTo("carole");
        ManagedKdcPrincipal service = user("p-2", "HTTP/x", null);
        service.setKind(ManagedKdcPrincipal.SERVICE);
        Mockito.when(this.repository.findPrincipal("tenant-a", "kdc-a", "p-2")).thenReturn(Mono.just(service));
        assertThat(code(() -> this.manager.restorePrincipal(tenant("tenant-a"), "p-2").block())).isEqualTo("KERBEROS_KDC_INVALID");
        Mockito.when(this.repository.findPrincipal("tenant-a", "kdc-a", "p-3")).thenReturn(Mono.empty());
        assertThat(code(() -> this.manager.restorePrincipal(tenant("tenant-a"), "p-3").block())).isEqualTo("KERBEROS_PRINCIPAL_NOT_FOUND");
        Mockito.when(this.repository.restoreUserPrincipal("tenant-a", "kdc-a", "p-4", 500))
                .thenReturn(Mono.error(new ManagedKdcRepositoryAdapter.UserLimitReached()));
        assertThat(code(() -> this.manager.restorePrincipal(tenant("tenant-a"), "p-4").block())).isEqualTo("KERBEROS_USER_LIMIT");
    }

    @Test
    @DisplayName("rapprochement, revue KG2c n° 4 : un realm recréé (tous les sub absents) ne révoque RIEN ; plafond d'un tour = max(5, 1/5 des utilisateurs)")
    void noMassRevocation() {
        kdcServed();
        List<ManagedKdcPrincipal> users = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            users.add(user("p-" + i, "u" + i, "sub-" + i));
        }
        Mockito.when(this.repository.findAllKdcs()).thenReturn(Flux.just(this.a));
        Mockito.when(this.repository.findPrincipals("tenant-a", "kdc-a")).thenReturn(Flux.fromIterable(users));
        Mockito.when(this.repository.findPrincipalsIncludingRetired("tenant-a", "kdc-a")).thenReturn(Flux.fromIterable(users));
        Mockito.when(this.directory.missingUsers(any(), any())).thenAnswer(inv -> Mono.just(Set.copyOf((java.util.Collection<String>) inv.getArgument(1))));
        assertThat(this.manager.reconcileDeletedUsers().block()).isEmpty();
        Mockito.verify(this.repository, Mockito.never()).revokeUserPrincipal(any(), any(), any(), any());
        Mockito.verify(this.scheduler, Mockito.never()).updatePrincipals(any(), any(), anyList());
        assertThat(ManagedKdcManager.maxRevocationsPerRound(3)).isEqualTo(5);
        assertThat(ManagedKdcManager.maxRevocationsPerRound(500)).isEqualTo(100);
    }

    @Test
    @DisplayName("rapprochement : un utilisateur supprimé de Keycloak est révoqué (raison deleted : DK1 ne le rétablit jamais) et son KDC repatché ; idempotent ; annuaire en panne : rien ne change, les autres KDC continuent")
    void reconciliation() {
        kdcServed();
        ManagedKdcPrincipal alice = user("p-a", "alice", "sub-a");
        ManagedKdcPrincipal bob = user("p-b", "bob", "sub-b");
        ManagedKdcPrincipal service = user("p-s", "HTTP/x", null);
        service.setKind(ManagedKdcPrincipal.SERVICE);
        Mockito.when(this.repository.findAllKdcs()).thenReturn(Flux.just(this.b, this.a));
        Mockito.when(this.repository.findPrincipals("tenant-a", "kdc-a")).thenReturn(Flux.just(alice, bob, service));
        Mockito.when(this.repository.findPrincipalsIncludingRetired("tenant-a", "kdc-a")).thenReturn(Flux.just(alice, bob, service));
        ManagedKdcPrincipal other = user("p-o", "olga", "sub-o");
        other.setKdcId("kdc-b");
        other.setTenantId("tenant-b");
        Mockito.when(this.repository.findPrincipals("tenant-b", "kdc-b")).thenReturn(Flux.just(other));
        Mockito.when(this.repository.findPrincipalsIncludingRetired("tenant-b", "kdc-b")).thenReturn(Flux.just(other));
        Mockito.when(this.repository.revokeUserPrincipal(any(), any(), any(), any())).thenReturn(Mono.just(true));
        // tenant-b: its directory does not answer.
        Mockito.when(this.directory.missingUsers(Mockito.argThat(t -> t != null && "tenant-b".equals(t.getId())), any()))
                .thenReturn(Mono.error(new IllegalStateException("keycloak down")));
        Mockito.when(this.directory.missingUsers(Mockito.argThat(t -> t != null && "tenant-a".equals(t.getId())), any()))
                .thenReturn(Mono.just(Set.of("sub-b")));

        List<String> revoked = this.manager.reconcileDeletedUsers().block();
        assertThat(revoked).containsExactly("tenant-a: p-b");
        Mockito.verify(this.repository).revokeUserPrincipal("tenant-a", "kdc-a", "p-b", ManagedKdcPrincipal.REVOKED_DELETED);
        Mockito.verify(this.repository, Mockito.never()).revokeUserPrincipal(eq("tenant-b"), any(), any(), any());
        Mockito.verify(this.scheduler, Mockito.times(1)).updatePrincipals(any(), eq(this.a), anyList());

        // Nothing missing any more: nothing written, no rollout.
        Mockito.when(this.directory.missingUsers(Mockito.argThat(t -> t != null && "tenant-a".equals(t.getId())), any())).thenReturn(Mono.just(Set.of()));
        assertThat(this.manager.reconcileDeletedUsers().block()).isEmpty();
        Mockito.verify(this.scheduler, Mockito.times(1)).updatePrincipals(any(), eq(this.a), anyList());
    }
}
