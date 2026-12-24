package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.ConflictException;
import graal.systems.core.InternalException;
import graal.systems.core.NothingWrittenException;
import graal.systems.core.Secret;
import graal.systems.core.ServiceUnavailableException;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.KdcKeys;
import graal.systems.system.ManagedKdc;
import graal.systems.system.ManagedKdcPrincipal;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.ManagedKdcRepositoryAdapter;
import graal.systems.system.adapter.ManagedKdcSchedulerAdapter;
import graal.systems.system.port.ManagedKdcManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

/** {@link ManagedKdcManager} (lot KG1): realm, names, rights before the body, keytabs, the identity of the runs. */
class ManagedKdcManagerTest {

    private static final String ROOT = "ab".repeat(32);

    private ManagedKdcRepositoryAdapter repository;
    private ManagedKdcSchedulerAdapter scheduler;
    private SecretManagerInputPort secrets;
    private RbacService rbac;
    private ManagedKdcManager manager;
    private final Tenant tenant = new Tenant();
    private final ManagedKdc kdc = new ManagedKdc();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.repository = Mockito.mock(ManagedKdcRepositoryAdapter.class);
        // Lot KG3: the per-KDC patch lock (in the database) lets the work through as is.
        Mockito.lenient().when(this.repository.underKdcLock(Mockito.any(), Mockito.any())).thenAnswer(inv -> inv.getArgument(1));
        this.scheduler = Mockito.mock(ManagedKdcSchedulerAdapter.class);
        this.secrets = Mockito.mock(SecretManagerInputPort.class);
        this.rbac = Mockito.mock(RbacService.class);
        Mockito.when(this.rbac.doIfPermission(any(Tenant.class), any(Scope.class), any(Mono.class))).thenAnswer(inv -> inv.getArgument(2));
        Mockito.when(this.rbac.doIfPermission(any(Tenant.class), any(Scope.class), any(Flux.class))).thenAnswer(inv -> inv.getArgument(2));
        this.manager = new ManagedKdcManager(this.repository, this.scheduler, this.secrets, this.rbac, Instant::now, "");
        this.tenant.setId("acme");
        this.kdc.setId("kdc-1");
        this.kdc.setTenantId("acme");
        this.kdc.setRealm("ACME.GRAAL");
        this.kdc.setRootSecretId("secret-1");
        this.kdc.setInfrastructureId("infra");
        this.kdc.setHost("kdc-x.ns.svc.cluster.local");
        Secret root = new Secret();
        root.setData(Base64.getEncoder().encodeToString(ROOT.getBytes(StandardCharsets.US_ASCII)));
        Mockito.when(this.secrets.internalOpenHeldSecret(any(), eq("secret-1"))).thenReturn(Mono.just(root));
        Mockito.when(this.scheduler.describe(any(), any())).thenAnswer(inv -> Mono.just(inv.getArgument(1)));
        Mockito.when(this.repository.touchKdc(any(), any(), any())).thenReturn(Mono.empty());
        // Review of DK1: a service never takes the name of a user principal (none here).
        Mockito.when(this.repository.findPrincipalByName(any(), any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.repository.markPrincipalsPending(any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.repository.databaseNow()).thenReturn(Mono.just(java.time.Instant.EPOCH));
    }

    private static ManagedKdcPrincipal principal(String id, String name, String kind, int kvno) {
        ManagedKdcPrincipal p = new ManagedKdcPrincipal();
        p.setId(id);
        p.setName(name);
        p.setKind(kind);
        p.setKvno(kvno);
        return p;
    }

    @Test
    @DisplayName("default realm: tenant id in uppercase, [A-Z0-9.-], suffix .GRAAL, 63 at most")
    void defaultRealm() {
        assertThat(ManagedKdcManager.defaultRealm("acme-corp_1")).isEqualTo("ACME-CORP-1.GRAAL");
        assertThat(ManagedKdcManager.defaultRealm("graal-admin")).isEqualTo("GRAAL-ADMIN.GRAAL");
        String longOne = ManagedKdcManager.defaultRealm("x".repeat(100));
        assertThat(longOne).hasSizeLessThanOrEqualTo(63).endsWith(".GRAAL").matches("^[A-Z0-9][A-Z0-9.-]{0,62}$");
        assertThat(ManagedKdcManager.defaultRealm("__")).isEqualTo("TENANT.GRAAL");
    }

    @Test
    @DisplayName("name of a service principal: service/host in lowercase, HTTP in uppercase (SPNEGO), reserved prefixes refused")
    void serviceNames() {
        assertThat(ManagedKdcManager.serviceNameProblem("hive/hms.acme.svc.cluster.local")).isNull();
        assertThat(ManagedKdcManager.serviceNameProblem("http/web-1.acme")).isNull();
        // K0 bench (2026-11-08): the kerberized namenode and datanode require HTTP/<host> (SPNEGO, case-sensitive).
        assertThat(ManagedKdcManager.serviceNameProblem("HTTP/nn.team-data.svc.cluster.local")).isNull();
        for (String refused : List.of("krbtgt/ACME.GRAAL", "kadmin/admin", "kiprop/x", "K/M", "run/project", "Http/x", "HIVE/x",
                "HTTPS/x", "HTTP/Host", "hive", "a/b/c", "hive/", " ")) {
            assertThat(ManagedKdcManager.serviceNameProblem(refused)).as(refused).isNotNull();
        }
    }

    @Test
    @DisplayName("the permission before the body: refused, the body is never read")
    @SuppressWarnings("unchecked")
    void rightBeforeBody() {
        Mockito.when(this.rbac.doIfPermission(any(Tenant.class), any(Scope.class), any(Mono.class)))
                .thenReturn(Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException()));
        AtomicBoolean read = new AtomicBoolean();
        Mono<Map<String, Object>> body = Mono.fromCallable(() -> {
            read.set(true);
            return Map.of("infrastructure_id", "infra");
        });
        assertThatThrownBy(() -> this.manager.createKdc(this.tenant, body).block()).isInstanceOf(InternalException.class);
        assertThatThrownBy(() -> this.manager.createPrincipal(this.tenant, body).block()).isInstanceOf(InternalException.class);
        assertThat(read).isFalse();
        Mockito.verifyNoInteractions(this.repository, this.secrets);
    }

    @Test
    @DisplayName("a second KDC: 409; without an image: 501 before anything")
    void conflictAndDisabled() {
        Mockito.when(this.repository.findKdc("acme")).thenReturn(Mono.just(this.kdc));
        assertThatThrownBy(() -> this.manager.createKdc(this.tenant, Mono.just(Map.of("infrastructure_id", "infra"))).block())
                .isInstanceOf(ConflictException.class);
        Mockito.when(this.scheduler.unavailable()).thenReturn("graal.kerberos.kdc.image is empty");
        assertThatThrownBy(() -> this.manager.createKdc(this.tenant, Mono.just(Map.of("infrastructure_id", "infra"))).block())
                .hasMessageContaining("kerberos.kdc");
        Mockito.verify(this.secrets, Mockito.never()).createSecret(any(), any());
    }

    @Test
    @DisplayName("creation: root key sealed as system, objects, row; cluster failure → secret removed")
    void creation() {
        Mockito.when(this.repository.findKdc("acme")).thenReturn(Mono.empty());
        Mockito.when(this.scheduler.prepare(any(), any())).thenReturn(Mono.empty());
        Secret sealed = new Secret();
        sealed.setId("sealed-1");
        Mockito.when(this.secrets.createSecret(any(), any())).thenReturn(Mono.just(sealed));
        Mockito.when(this.scheduler.create(any(), any(), any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.repository.createKdc(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        ManagedKdc created = this.manager.createKdc(this.tenant, Mono.just(Map.of("infrastructure_id", "infra"))).block();
        assertThat(created.getRealm()).isEqualTo("ACME.GRAAL");
        assertThat(created.getRootSecretId()).isEqualTo("sealed-1");
        Mockito.verify(this.scheduler).create(any(), any(), ArgumentMatchers.matches("^[0-9a-f]{64}$"), eq(List.of()));

        Mockito.when(this.scheduler.create(any(), any(), any(), any())).thenReturn(Mono.error(new IllegalStateException("cluster")));
        Mockito.when(this.scheduler.delete(any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.secrets.internalDeleteHeldSecret(any(), eq("sealed-1"))).thenReturn(Mono.just(sealed));
        assertThatThrownBy(() -> this.manager.createKdc(this.tenant, Mono.just(Map.of("infrastructure_id", "infra", "realm", "OTHER.GRAAL"))).block())
                .hasMessageContaining("cluster");
        Mockito.verify(this.secrets).internalDeleteHeldSecret(any(), eq("sealed-1"));
        assertThatThrownBy(() -> this.manager.createKdc(this.tenant, Mono.just(Map.of("infrastructure_id", "infra", "realm", "bad realm"))).block())
                .hasMessageContaining("KERBEROS_KDC_INVALID");
    }

    @Test
    @DisplayName("keytab: a service principal, yes (KdcKeys); a run principal, never; absent: 404")
    void keytabs() {
        Mockito.when(this.repository.findKdc("acme")).thenReturn(Mono.just(this.kdc));
        Mockito.when(this.repository.findPrincipal("acme", "kdc-1", "s")).thenReturn(Mono.just(principal("s", "hive/hms.acme", "service", 3)));
        Mockito.when(this.repository.findPrincipal("acme", "kdc-1", "r")).thenReturn(Mono.just(principal("r", "run/p1", "run", 1)));
        Mockito.when(this.repository.findPrincipal("acme", "kdc-1", "x")).thenReturn(Mono.empty());
        assertThat(this.manager.keytab(this.tenant, "s").block()).isEqualTo(KdcKeys.keytab(ROOT, "ACME.GRAAL", "hive/hms.acme", 3));
        assertThatThrownBy(() -> this.manager.keytab(this.tenant, "r").block()).isInstanceOf(InternalException.class)
                .isNotInstanceOf(NothingWrittenException.class).hasMessageContaining("never downloaded");
        assertThatThrownBy(() -> this.manager.keytab(this.tenant, "x").block()).isInstanceOf(NothingWrittenException.class);
        Mockito.when(this.repository.findKdc("acme")).thenReturn(Mono.empty());
        assertThatThrownBy(() -> this.manager.keytab(this.tenant, "s").block()).isInstanceOf(NothingWrittenException.class);
    }

    @Test
    @DisplayName("service principal: written, then the Deployment receives the complete list (without waiting)")
    void principalCreation() {
        Mockito.when(this.repository.findKdc("acme")).thenReturn(Mono.just(this.kdc));
        Mockito.when(this.repository.createPrincipal(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        List<ManagedKdcPrincipal> all = List.of(principal("1", "run/p1", "run", 1), principal("2", "hive/hms.acme", "service", 1));
        Mockito.when(this.repository.findPrincipals("acme", "kdc-1")).thenReturn(Flux.fromIterable(all));
        Mockito.when(this.scheduler.updatePrincipals(any(), any(), any())).thenReturn(Mono.empty());
        ManagedKdcPrincipal created = this.manager.createPrincipal(this.tenant, Mono.just(Map.of("name", "hive/hms.acme"))).block();
        assertThat(created.getPrincipal()).isEqualTo("hive/hms.acme@ACME.GRAAL");
        assertThat(created.getKind()).isEqualTo("service");
        Mockito.verify(this.scheduler).updatePrincipals(any(), eq(this.kdc), eq(all));
        Mockito.verify(this.scheduler, Mockito.never()).awaitPrincipals(any(), any(), any(), any());
        Mockito.doReturn(Mono.empty()).when(this.repository).createPrincipal(any());
        assertThatThrownBy(() -> this.manager.createPrincipal(this.tenant, Mono.just(Map.of("name", "hive/hms.acme"))).block())
                .isInstanceOf(ConflictException.class);
        assertThatThrownBy(() -> this.manager.createPrincipal(this.tenant, Mono.just(Map.of("name", "run/p2"))).block())
                .hasMessageContaining("reserved");
    }

    @Test
    @DisplayName("runs: principal run/<project> created on the fly, KDC patched and awaited, keytab from KdcKeys; without a KDC 400; not ready 503")
    void runIdentity() {
        Mockito.when(this.repository.findKdc("acme")).thenReturn(Mono.just(this.kdc));
        Mockito.when(this.repository.findPrincipalByName("acme", "kdc-1", "run/p1")).thenReturn(Mono.empty());
        Mockito.when(this.repository.createPrincipal(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        Mockito.when(this.repository.findPrincipals("acme", "kdc-1")).thenReturn(Flux.just(principal("1", "run/p1", "run", 1)));
        Mockito.when(this.scheduler.updatePrincipals(any(), any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.scheduler.awaitPrincipals(any(), any(), any(), eq(Duration.ofSeconds(1)))).thenReturn(Mono.just(false));
        Mockito.when(this.scheduler.awaitPrincipals(any(), any(), any(), eq(Duration.ofSeconds(30)))).thenReturn(Mono.just(true));
        ManagedKdcManagerInputPort.RunIdentity identity = this.manager.runIdentity(this.tenant, "p1").block();
        assertThat(identity.principal()).isEqualTo("run/p1@ACME.GRAAL");
        assertThat(identity.kdc()).isEqualTo("kdc-x.ns.svc.cluster.local:88");
        assertThat(Base64.getDecoder().decode(identity.keytab())).isEqualTo(KdcKeys.keytab(ROOT, "ACME.GRAAL", "run/p1", 1));
        assertThat(identity.toString()).doesNotContain(identity.keytab());
        Mockito.verify(this.repository).createPrincipal(ArgumentMatchers.argThat(p -> "run".equals(p.getKind()) && "p1".equals(p.getProjectId())));
        Mockito.verify(this.scheduler).updatePrincipals(any(), any(), any());

        Mockito.when(this.scheduler.awaitPrincipals(any(), any(), any(), eq(Duration.ofSeconds(30)))).thenReturn(Mono.just(false));
        assertThatThrownBy(() -> this.manager.runIdentity(this.tenant, "p1").block()).isInstanceOf(ServiceUnavailableException.class)
                .hasMessageContaining("KERBEROS_KDC_NOT_READY");

        Mockito.when(this.repository.findKdc("acme")).thenReturn(Mono.empty());
        assertThatThrownBy(() -> this.manager.runIdentity(this.tenant, "p1").block()).isInstanceOf(InternalException.class)
                .isNotInstanceOf(NothingWrittenException.class).hasMessageContaining("KERBEROS_KDC_NOT_FOUND");
    }
}
