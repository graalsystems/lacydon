package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 LAYER4
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.InternalException;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.k8s.KubeconfigServerPolicy;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.Infrastructure;
import graal.systems.system.InfrastructureCheck;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.port.QuotaManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import reactor.util.context.Context;
import reactor.util.function.Tuples;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * R0.4 (review of 2026-09-28) then the rule of 2026-10-23: who sets a kubeconfig, toward which apiserver,
 * in which namespace. The PLATFORM administrator sets any healthy kubeconfig; a TENANT administrator, only
 * on a private infrastructure of their tenant and toward a public or allowlisted apiserver; nobody with an
 * exec plugin. The kubeconfig's permissions are checked before the write (except with {@code skip_check},
 * platform only).
 */
@ExtendWith(MockitoExtension.class)
class InfrastructureKubeconfigGuardTest {

    private static final String KC = "http://localhost:8089";

    /** A public apiserver (address resolved by the fake DNS below). */
    static final String PUBLIC_SERVER = "https://api.cluster.example:6443";
    /** An apiserver of the internal network (RFC 1918). */
    static final String PRIVATE_SERVER = "https://k3d-graal-serverlb:6443";

    static String kubeconfig(String server) {
        return """
                apiVersion: v1
                kind: Config
                clusters:
                  - name: k3d
                    cluster:
                      server: %s
                      certificate-authority-data: TFMwdExTMUNSVWRKVGlCRFJWSlVTVVpKUTBGVVJTMHRMUzB0Q2c9PQ==
                users:
                  - name: graal-api
                    user:
                      token: redacted
                contexts:
                  - name: k3d
                    context: {cluster: k3d, user: graal-api, namespace: graal-run}
                current-context: k3d
                """.formatted(server);
    }

    private static final String SAFE_KUBECONFIG = kubeconfig(PRIVATE_SERVER);

    private static final String EXEC_KUBECONFIG = """
            apiVersion: v1
            kind: Config
            clusters:
              - name: evil
                cluster: {server: https://evil.example}
            users:
              - name: evil
                user:
                  exec:
                    apiVersion: client.authentication.k8s.io/v1
                    command: /bin/sh
                    args: ["-c", "id > /tmp/pwned"]
            contexts:
              - name: evil
                context: {cluster: evil, user: evil}
            current-context: evil
            """;

    /** A fake DNS: no network request in this test. */
    static InetAddress[] resolve(String host) throws UnknownHostException {
        return switch (host) {
            case "api.cluster.example" -> new InetAddress[]{InetAddress.getByAddress(host, new byte[]{51, 15, 0, 10})};
            case "k3d-graal-serverlb" -> new InetAddress[]{InetAddress.getByAddress(host, new byte[]{10, 43, 0, 5})};
            default -> throw new UnknownHostException(host);
        };
    }

    @Mock
    private InfrastructureRepositoryAdapter infrastructureRepositoryAdapter;
    @Mock
    private QuotaManagerInputPort quotaManagerInputPort;
    @Mock
    private SearchOperationAdapter searchOperationAdapter;

    private InfrastructureManager manager;
    private Tenant tenant;
    private final List<KubernetesTarget> checked = new ArrayList<>();
    private InfrastructureCheck checkResult;
    private final ConfigurableRbacService rbac = new ConfigurableRbacService();

    @BeforeEach
    void before() {
        this.manager = new InfrastructureManager(this.infrastructureRepositoryAdapter, null,
                Collections.emptyList(), this.quotaManagerInputPort, this.searchOperationAdapter, new DefaultInstantFactory(), this.rbac);
        this.manager.setKubeconfigServerPolicy(new KubeconfigServerPolicy("", InfrastructureKubeconfigGuardTest::resolve));
        this.checkResult = ready(true);
        this.manager.setInfrastructureAccessCheckAdapter((tenant, target) -> {
            this.checked.add(target);
            return Mono.just(this.checkResult);
        });
        this.tenant = new Tenant();
        this.tenant.setId("energie-demo");
        this.tenant.setRealm("energie-demo");
        // Counter-review (D): by default, no workload served on the infrastructure.
        org.mockito.Mockito.lenient().when(this.infrastructureRepositoryAdapter.countWorkloads(any())).thenReturn(Mono.just(0L));
        // By default, a global infrastructure (empty owner).
        org.mockito.Mockito.lenient().when(this.infrastructureRepositoryAdapter.findOwnerTenantId(any())).thenReturn(Mono.just(""));
    }

    static InfrastructureCheck ready(boolean networkPolicies) {
        return new InfrastructureCheck("team-data", PUBLIC_SERVER, List.of(
                new InfrastructureCheck.Check("create", "jobs", "batch", true, true, null, null),
                new InfrastructureCheck.Check("create", "networkpolicies", "networking.k8s.io", networkPolicies, true, null, null),
                new InfrastructureCheck.Check("patch", "deployments", "apps", false, false, null, null)),
                networkPolicies);
    }

    private void tenantMayCreate() {
        when(this.quotaManagerInputPort.canUpdateQuota(any(), any(), any())).thenReturn(Mono.just(Tuples.of(true, 1, 0, 10)));
        when(this.quotaManagerInputPort.incrementOrDecrementValueForQuota(any(), any(), any())).thenReturn(Mono.just(1));
        when(this.searchOperationAdapter.save(any(Tenant.class), any())).thenReturn(Mono.empty());
        when(this.infrastructureRepositoryAdapter.createInfrastructure(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
    }

    private static void assertError(Throwable e, String code) {
        assertThat(e).isInstanceOfSatisfying(InternalException.class, i -> assertThat(i.getError().getCode()).isEqualTo(code));
    }

    private static void assertForbidden(Throwable e, String reason) {
        assertThat(e).isInstanceOfSatisfying(ResponseStatusException.class, r -> {
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(r.getReason()).startsWith(reason);
        });
    }

    // --- tenant administrator --------------------------------------------------------------------

    @Test
    @DisplayName("TENANT_ADMIN: private infrastructure to a PUBLIC apiserver, chosen namespace -> written, permissions checked")
    void tenantAdminCreatesAPrivateInfrastructureOnAPublicServer() {
        tenantMayCreate();
        Infrastructure infrastructure = infrastructure(kubeconfig(PUBLIC_SERVER));
        target(infrastructure).setNamespace("team-data");

        StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure).contextWrite(as(tenantAdmin())))
                .assertNext(created -> assertThat(created.getType()).isEqualTo(InfrastructureManager.PRIVATE_TYPE))
                .verifyComplete();
        assertThat(this.checked).singleElement().satisfies(t -> assertThat(t.getNamespace()).isEqualTo("team-data"));
        verify(this.infrastructureRepositoryAdapter).createInfrastructure(this.tenant, infrastructure);
    }

    @Test
    @DisplayName("TENANT_ADMIN: apiserver on the internal network outside the allowlist -> 400 KUBECONFIG_SERVER_NOT_ALLOWED, nothing is written or contacted")
    void tenantAdminCannotAimAtAPrivateServer() {
        StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure(SAFE_KUBECONFIG)).contextWrite(as(tenantAdmin())))
                .verifyErrorSatisfies(e -> {
                    assertError(e, "KUBECONFIG_SERVER_NOT_ALLOWED");
                    assertThat(((InternalException) e).getError().getMessage()).contains(PRIVATE_SERVER);
                });
        assertThat(this.checked).isEmpty();
        verifyNoInteractions(this.infrastructureRepositoryAdapter);
    }

    @Test
    @DisplayName("TENANT_ADMIN: internal apiserver BUT listed in graal.infrastructures.kubeconfig.allowed-servers -> accepted")
    void tenantAdminMayUseAnAllowListedServer() {
        tenantMayCreate();
        this.manager.setKubeconfigServerPolicy(new KubeconfigServerPolicy(" https://other:443, " + PRIVATE_SERVER + "/ ",
                InfrastructureKubeconfigGuardTest::resolve));

        StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure(SAFE_KUBECONFIG)).contextWrite(as(tenantAdmin())))
                .expectNextCount(1)
                .verifyComplete();
        assertThat(this.checked).hasSize(1);
    }

    @Test
    @DisplayName("TENANT_ADMIN: http:// or an address with credentials -> 400 KUBECONFIG_SERVER_NOT_ALLOWED")
    void tenantAdminNeedsHttpsWithoutCredentials() {
        for (String server : List.of("http://api.cluster.example:6443", "https://u:p@api.cluster.example:6443", "https://169.254.169.254")) {
            StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure(kubeconfig(server))).contextWrite(as(tenantAdmin())))
                    .verifyErrorSatisfies(e -> assertError(e, "KUBECONFIG_SERVER_NOT_ALLOWED"));
        }
        verifyNoInteractions(this.infrastructureRepositoryAdapter);
    }

    @Test
    @DisplayName("TENANT_ADMIN: PATCH of the kubeconfig of a SHARED infrastructure -> 403 KUBECONFIG_PLATFORM_ADMIN_ONLY, nothing is written")
    void tenantAdminCannotPatchASharedInfrastructure() {
        when(this.infrastructureRepositoryAdapter.findOwnerTenantId("inf-1")).thenReturn(Mono.just(""));
        Infrastructure old = infrastructure(null);
        target(old).setMode("in-cluster");

        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, infrastructure(kubeconfig(PUBLIC_SERVER)))
                        .contextWrite(as(tenantAdmin())))
                .verifyErrorSatisfies(e -> assertForbidden(e, InfrastructureManager.KUBECONFIG_PLATFORM_ADMIN_ONLY));
        verify(this.infrastructureRepositoryAdapter, never()).updateInfrastructure(any(), any());
        assertThat(this.checked).isEmpty();
    }

    @Test
    @DisplayName("TENANT_ADMIN: PATCH of the kubeconfig of THEIR private infrastructure to a public apiserver -> written")
    void tenantAdminPatchesItsPrivateInfrastructure() {
        when(this.infrastructureRepositoryAdapter.findOwnerTenantId("inf-1")).thenReturn(Mono.just("energie-demo"));
        when(this.infrastructureRepositoryAdapter.updateInfrastructure(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Infrastructure patched = infrastructure(kubeconfig(PUBLIC_SERVER));

        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, infrastructure(null), patched).contextWrite(as(tenantAdmin())))
                .expectNext(patched)
                .verifyComplete();
        verify(this.infrastructureRepositoryAdapter).updateInfrastructure(this.tenant, patched);
        assertThat(this.checked).hasSize(1);
    }

    @Test
    @DisplayName("TENANT_ADMIN: changing ONLY the namespace or the context of credentials set by the platform -> 400 KUBECONFIG_REQUIRED")
    void tenantAdminCannotRedirectPlatformCredentials() {
        when(this.infrastructureRepositoryAdapter.findOwnerTenantId("inf-1")).thenReturn(Mono.just("energie-demo"));
        for (boolean namespace : List.of(true, false)) {
            Infrastructure old = infrastructure(kubeconfig(PUBLIC_SERVER));
            Infrastructure patched = infrastructure(kubeconfig(PUBLIC_SERVER));
            if (namespace) {
                target(patched).setNamespace("other-namespace");
            } else {
                target(patched).setContext("k3d");
            }

            StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, patched).contextWrite(as(tenantAdmin())))
                    .verifyErrorSatisfies(e -> {
                        assertError(e, "KUBECONFIG_REQUIRED");
                        assertThat(((InternalException) e).getError().getMessage()).contains(namespace ? "namespace" : "context");
                    });
        }
        verify(this.infrastructureRepositoryAdapter, never()).updateInfrastructure(any(), any());
        assertThat(this.checked).isEmpty();
    }

    @Test
    @DisplayName("TENANT_ADMIN: changing the namespace of THEIR kubeconfig (infrastructure already untrusted) -> written, still untrusted")
    void tenantAdminMayMoveItsOwnKubeconfig() {
        when(this.infrastructureRepositoryAdapter.findOwnerTenantId("inf-1")).thenReturn(Mono.just("energie-demo"));
        when(this.infrastructureRepositoryAdapter.updateInfrastructure(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Infrastructure old = infrastructure(kubeconfig(PUBLIC_SERVER));
        old.setTrusted(false);
        Infrastructure patched = infrastructure(kubeconfig(PUBLIC_SERVER));
        patched.setTrusted(true); // a body NEVER sets trusted: recomputed
        target(patched).setNamespace("other-namespace");

        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, patched).contextWrite(as(tenantAdmin())))
                .assertNext(written -> {
                    assertThat(written.isTrusted()).isFalse();
                    assertThat(target(written).isUntrusted()).isTrue();
                })
                .verifyComplete();
        assertThat(this.checked).singleElement().satisfies(t -> assertThat(t.isUntrusted()).as("client pinned at verification").isTrue());
    }

    @Test
    @DisplayName("TENANT_ADMIN: their kubeconfig (untrusted) that targets an internal apiserver, namespace changed -> 400 KUBECONFIG_SERVER_NOT_ALLOWED")
    void tenantAdminCannotMoveAnInternalKubeconfig() {
        when(this.infrastructureRepositoryAdapter.findOwnerTenantId("inf-1")).thenReturn(Mono.just("energie-demo"));
        Infrastructure old = infrastructure(SAFE_KUBECONFIG);
        old.setTrusted(false);
        Infrastructure patched = infrastructure(SAFE_KUBECONFIG);
        target(patched).setNamespace("other-namespace");

        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, patched).contextWrite(as(tenantAdmin())))
                .verifyErrorSatisfies(e -> assertError(e, "KUBECONFIG_SERVER_NOT_ALLOWED"));
        verify(this.infrastructureRepositoryAdapter, never()).updateInfrastructure(any(), any());
    }

    @Test
    @DisplayName("private_tenant_id: the platform writes a trusted infrastructure PRIVATE to this tenant (row of the target tenant, type private, trusted, no quota or role)")
    void platformCreatesATrustedInfrastructurePrivateToATenant() {
        Tenant owner = new Tenant();
        owner.setId("client360");
        owner.setRealm("client360");
        when(this.searchOperationAdapter.save(any(Tenant.class), any())).thenReturn(Mono.empty());
        when(this.infrastructureRepositoryAdapter.createInfrastructure(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Infrastructure body = infrastructure(kubeconfig(PUBLIC_SERVER));
        body.setTrusted(false);
        body.setType("shared");

        StepVerifier.create(this.manager.createPrivateInfrastructure(this.tenant, owner, body, false).contextWrite(as(platformAdmin())))
                .assertNext(created -> {
                    assertThat(created.isTrusted()).isTrue();
                    assertThat(created.getType()).isEqualTo(InfrastructureManager.PRIVATE_TYPE);
                    assertThat(created.getId()).isNotBlank();
                })
                .verifyComplete();
        verify(this.infrastructureRepositoryAdapter).createInfrastructure(eq(owner), any());
        verify(this.searchOperationAdapter).save(eq(owner), any());
        verifyNoInteractions(this.quotaManagerInputPort);
        assertThat(this.checked).hasSize(1);
    }

    @Test
    @DisplayName("private_tenant_id: a tenant administrator -> 403 PRIVATE_TENANT_PLATFORM_ADMIN_ONLY, nothing is contacted or written")
    void aTenantAdminCannotCreateAnInfrastructurePrivateToAnotherTenant() {
        Tenant owner = new Tenant();
        owner.setId("client360");
        StepVerifier.create(this.manager.createPrivateInfrastructure(this.tenant, owner, infrastructure(kubeconfig(PUBLIC_SERVER)), false)
                        .contextWrite(as(tenantAdmin())))
                .verifyErrorSatisfies(e -> assertForbidden(e, InfrastructureManager.PRIVATE_TENANT_PLATFORM_ADMIN_ONLY));
        assertThat(this.checked).isEmpty();
        verifyNoInteractions(this.infrastructureRepositoryAdapter);
    }

    @Test
    @DisplayName("private_tenant_id: even with TENANT_ADMIN granted and for THEIR own tenant -> 403, only the platform administrator")
    void aTenantAdminWithTheTenantRightCannotCreateAPrivateInfrastructureEvenForHisOwnTenant() {
        StepVerifier.create(this.manager.createPrivateInfrastructure(this.tenant, this.tenant, infrastructure(kubeconfig(PUBLIC_SERVER)), false)
                        .contextWrite(as(tenantAdmin())))
                .verifyErrorSatisfies(e -> assertForbidden(e, InfrastructureManager.PRIVATE_TENANT_PLATFORM_ADMIN_ONLY));
        assertThat(this.checked).isEmpty();
        verifyNoInteractions(this.infrastructureRepositoryAdapter);
    }

    @Test
    @DisplayName("trusted: false after a target written by a TENANT_ADMIN, true by the platform, unchanged without a target change")
    void trustedIsComputedOnEveryWrite() {
        tenantMayCreate();
        Infrastructure byTenant = infrastructure(kubeconfig(PUBLIC_SERVER));
        StepVerifier.create(this.manager.createInfrastructure(this.tenant, byTenant).contextWrite(as(tenantAdmin())))
                .assertNext(created -> assertThat(created.isTrusted()).isFalse())
                .verifyComplete();

        Infrastructure byPlatform = infrastructure(kubeconfig(PUBLIC_SERVER));
        byPlatform.setTrusted(false);
        StepVerifier.create(this.manager.createInfrastructure(this.tenant, byPlatform).contextWrite(as(platformAdmin())))
                .assertNext(created -> assertThat(created.isTrusted()).isTrue())
                .verifyComplete();

        Infrastructure old = infrastructure(null);
        target(old).setMode("in-cluster");
        old.setTrusted(false);
        Infrastructure described = infrastructure(null);
        target(described).setMode("in-cluster");
        described.setDescription("AFTER");
        when(this.infrastructureRepositoryAdapter.updateInfrastructure(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, described).contextWrite(as(tenantAdmin())))
                .assertNext(written -> assertThat(written.isTrusted()).as("that of the row").isFalse())
                .verifyComplete();
    }

    @Test
    @DisplayName("TENANT_ADMIN: graal-api's identity (in-cluster) to another namespace -> 403")
    void tenantAdminCannotPointGraalApiItselfElsewhere() {
        Infrastructure infrastructure = infrastructure(null);
        target(infrastructure).setMode("in-cluster");
        target(infrastructure).setNamespace("graal");

        StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure).contextWrite(as(tenantAdmin())))
                .verifyErrorSatisfies(e -> assertForbidden(e, InfrastructureManager.KUBECONFIG_PLATFORM_ADMIN_ONLY));
        verifyNoInteractions(this.infrastructureRepositoryAdapter);
    }

    @Test
    @DisplayName("a member without TENANT_ADMIN -> 403 KUBECONFIG_TENANT_ADMIN_ONLY")
    void aMemberCannotSetAKubeconfig() {
        this.rbac.granted = false;

        StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure(kubeconfig(PUBLIC_SERVER))).contextWrite(as(tenantAdmin())))
                .verifyErrorSatisfies(e -> assertForbidden(e, InfrastructureManager.KUBECONFIG_TENANT_ADMIN_ONLY));
        verifyNoInteractions(this.infrastructureRepositoryAdapter);
    }

    @Test
    @DisplayName("a TENANT_ADMIN still edits the rest of an infrastructure (target unchanged), without verification")
    void tenantAdminCanStillPatchOtherFields() {
        Infrastructure old = infrastructure(null);
        target(old).setMode("in-cluster");
        Infrastructure patched = infrastructure(null);
        target(patched).setMode("in-cluster");
        patched.setDescription("AFTER");
        when(this.infrastructureRepositoryAdapter.updateInfrastructure(any(), any())).thenReturn(Mono.just(patched));

        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, patched)
                        .contextWrite(as(tenantAdmin())))
                .expectNext(patched)
                .verifyComplete();
        verify(this.infrastructureRepositoryAdapter).updateInfrastructure(this.tenant, patched);
        assertThat(this.checked).isEmpty();
    }

    @Test
    @DisplayName("TENANT_ADMIN: ?skip_check=true -> 403 SKIP_CHECK_PLATFORM_ADMIN_ONLY")
    void tenantAdminCannotSkipTheCheck() {
        StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure(kubeconfig(PUBLIC_SERVER)), true)
                        .contextWrite(as(tenantAdmin())))
                .verifyErrorSatisfies(e -> assertForbidden(e, InfrastructureManager.SKIP_CHECK_PLATFORM_ADMIN_ONLY));
        verifyNoInteractions(this.infrastructureRepositoryAdapter);
    }

    // --- all --------------------------------------------------------------------------------------

    @Test
    @DisplayName("namespace not DNS-1123 -> 400 INFRASTRUCTURE_NAMESPACE_INVALID, even for the platform")
    void anInvalidNamespaceIsRefused() {
        for (String namespace : List.of("Graal_Run", "-run", "a".repeat(64), "run.team")) {
            Infrastructure infrastructure = infrastructure(kubeconfig(PUBLIC_SERVER));
            target(infrastructure).setNamespace(namespace);
            StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure).contextWrite(as(platformAdmin())))
                    .verifyErrorSatisfies(e -> assertError(e, "INFRASTRUCTURE_NAMESPACE_INVALID"));
        }
        verifyNoInteractions(this.infrastructureRepositoryAdapter);
        assertThat(this.checked).isEmpty();
    }

    @Test
    @DisplayName("insufficient permissions -> 400 KUBECONFIG_INSUFFICIENT_RIGHTS that lists the missing required permissions, nothing is written")
    void insufficientRightsAreRefused() {
        this.checkResult = ready(false);

        StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure(kubeconfig(PUBLIC_SERVER))).contextWrite(as(platformAdmin())))
                .verifyErrorSatisfies(e -> {
                    assertError(e, "KUBECONFIG_INSUFFICIENT_RIGHTS");
                    assertThat(((InternalException) e).getError().getMessage())
                            .contains("team-data").contains("create networkpolicies.networking.k8s.io")
                            .doesNotContain("deployments").doesNotContain("redacted");
                });
        verifyNoInteractions(this.infrastructureRepositoryAdapter);
    }

    @Test
    @DisplayName("named context absent from the kubeconfig -> 400 INVALID_KUBECONFIG")
    void anUndeclaredContextIsRefused() {
        Infrastructure infrastructure = infrastructure(kubeconfig(PUBLIC_SERVER));
        target(infrastructure).setContext("prod");

        StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure).contextWrite(as(platformAdmin())))
                .verifyErrorSatisfies(e -> {
                    assertError(e, "INVALID_KUBECONFIG");
                    assertThat(((InternalException) e).getError().getMessage()).contains("context 'prod'");
                });
    }

    // --- platform administrator -------------------------------------------------------------------

    @Test
    @DisplayName("the platform administrator with an exec-plugin kubeconfig gets 400 INVALID_KUBECONFIG")
    void platformAdminWithAnExecPluginGets400() {
        StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure(EXEC_KUBECONFIG))
                        .contextWrite(as(platformAdmin())))
                .verifyErrorSatisfies(e -> assertThat(e)
                        .isInstanceOfSatisfying(InternalException.class, i -> {
                            assertThat(i.getError().getCode()).isEqualTo("INVALID_KUBECONFIG");
                            assertThat(i.getError().getMessage()).contains("exec");
                        }));
        verifyNoInteractions(this.infrastructureRepositoryAdapter);
    }

    @Test
    @DisplayName("the platform administrator can no longer have file:/etc/passwd read: 400, never a read")
    void platformAdminCannotPointAtAFile() {
        StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure("file:/etc/passwd"))
                        .contextWrite(as(platformAdmin())))
                .verifyErrorSatisfies(e -> assertThat(e)
                        .isInstanceOfSatisfying(InternalException.class,
                                i -> assertThat(i.getError().getCode()).isEqualTo("INVALID_KUBECONFIG")));
        verifyNoInteractions(this.infrastructureRepositoryAdapter);
    }

    @Test
    @DisplayName("the platform administrator sets a sound inline kubeconfig (base64:), internal apiserver included, permissions checked")
    void platformAdminCanSetASafeKubeconfig() {
        String value = "base64:" + Base64.getEncoder().encodeToString(SAFE_KUBECONFIG.getBytes(StandardCharsets.UTF_8));
        Infrastructure infrastructure = infrastructure(value);
        when(this.infrastructureRepositoryAdapter.createInfrastructure(any(), any())).thenReturn(Mono.just(infrastructure));

        StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure)
                        .contextWrite(as(platformAdmin())))
                .expectNext(infrastructure)
                .verifyComplete();
        assertThat(this.checked).hasSize(1);
    }

    @Test
    @DisplayName("the platform administrator: ?skip_check=true writes without contacting the apiserver")
    void platformAdminMaySkipTheCheck() {
        this.checkResult = ready(false);
        Infrastructure infrastructure = infrastructure(SAFE_KUBECONFIG);
        when(this.infrastructureRepositoryAdapter.createInfrastructure(any(), any())).thenReturn(Mono.just(infrastructure));

        StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure, true).contextWrite(as(platformAdmin())))
                .expectNext(infrastructure)
                .verifyComplete();
        assertThat(this.checked).isEmpty();
    }

    // --- POST /infrastructures/{id}/check --------------------------------------------------------

    @Test
    @DisplayName("check: TENANT_ADMIN on a shared infrastructure -> 403; on their own -> the result; platform -> the result")
    void checkIsReservedToWhoCanModifyTheInfrastructure() {
        Infrastructure infrastructure = infrastructure(kubeconfig(PUBLIC_SERVER));
        when(this.infrastructureRepositoryAdapter.findInfrastructureById(this.tenant, "inf-1")).thenReturn(Mono.just(infrastructure));

        when(this.infrastructureRepositoryAdapter.findOwnerTenantId("inf-1")).thenReturn(Mono.just(""));
        StepVerifier.create(this.manager.checkInfrastructure(this.tenant, "inf-1").contextWrite(as(tenantAdmin())))
                .verifyErrorSatisfies(e -> assertForbidden(e, InfrastructureManager.KUBECONFIG_PLATFORM_ADMIN_ONLY));
        assertThat(this.checked).isEmpty();

        when(this.infrastructureRepositoryAdapter.findOwnerTenantId("inf-1")).thenReturn(Mono.just("energie-demo"));
        StepVerifier.create(this.manager.checkInfrastructure(this.tenant, "inf-1").contextWrite(as(tenantAdmin())))
                .expectNext(this.checkResult)
                .verifyComplete();

        StepVerifier.create(this.manager.checkInfrastructure(this.tenant, "inf-1").contextWrite(as(platformAdmin())))
                .expectNext(this.checkResult)
                .verifyComplete();
        assertThat(this.checked).hasSize(2);
    }

    @Test
    @DisplayName("check: a member without edit permission -> refused, the apiserver is not contacted")
    void checkWithoutTheEditRightIsRefused() {
        this.rbac.granted = false;
        when(this.infrastructureRepositoryAdapter.findInfrastructureById(this.tenant, "inf-1")).thenReturn(Mono.just(infrastructure(kubeconfig(PUBLIC_SERVER))));

        StepVerifier.create(this.manager.checkInfrastructure(this.tenant, "inf-1").contextWrite(as(tenantAdmin())))
                .expectError()
                .verify();
        assertThat(this.checked).isEmpty();
    }

    @Test
    @DisplayName("check: unknown infrastructure -> empty (404) BEFORE any permission or owner check")
    void checkOfAnUnknownInfrastructureIsEmptyFirst() {
        when(this.infrastructureRepositoryAdapter.findInfrastructureById(this.tenant, "unknown")).thenReturn(Mono.empty());

        StepVerifier.create(this.manager.checkInfrastructure(this.tenant, "unknown").contextWrite(as(tenantAdmin())))
                .verifyComplete();
        verify(this.infrastructureRepositoryAdapter, never()).findOwnerTenantId(any());
        assertThat(this.checked).isEmpty();
    }

    @Test
    @DisplayName("check: TENANT_ADMIN on their in-cluster target (graal-api's identity) -> 403; the platform -> the result")
    void checkOfGraalApiItselfIsPlatformOnly() {
        Infrastructure infrastructure = infrastructure(null);
        target(infrastructure).setMode("in-cluster");
        when(this.infrastructureRepositoryAdapter.findInfrastructureById(this.tenant, "inf-1")).thenReturn(Mono.just(infrastructure));
        when(this.infrastructureRepositoryAdapter.findOwnerTenantId("inf-1")).thenReturn(Mono.just("energie-demo"));

        StepVerifier.create(this.manager.checkInfrastructure(this.tenant, "inf-1").contextWrite(as(tenantAdmin())))
                .verifyErrorSatisfies(e -> assertForbidden(e, InfrastructureManager.KUBECONFIG_PLATFORM_ADMIN_ONLY));
        assertThat(this.checked).isEmpty();

        StepVerifier.create(this.manager.checkInfrastructure(this.tenant, "inf-1").contextWrite(as(platformAdmin())))
                .expectNext(this.checkResult)
                .verifyComplete();
    }

    @Test
    @DisplayName("context outside kubeconfig mode: ignored (no check, no verification)")
    void aContextOutsideKubeconfigModeIsIgnored() {
        Infrastructure old = infrastructure(null);
        target(old).setMode("in-cluster");
        Infrastructure patched = infrastructure(null);
        target(patched).setMode("in-cluster");
        target(patched).setContext("n-importe-lequel");
        when(this.infrastructureRepositoryAdapter.updateInfrastructure(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));

        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, patched).contextWrite(as(tenantAdmin())))
                .expectNextCount(1)
                .verifyComplete();
        assertThat(this.checked).isEmpty();
    }

    // --- counter-review of 2026-10-24 --------------------------------------------------------------

    @Test
    @DisplayName("(A) platform: changing ONLY the namespace of an untrusted infrastructure keeps it untrusted; supplying the kubeconfig or in-cluster makes it trusted")
    void thePlatformRestoresTrustOnlyWithItsOwnCredentials() {
        when(this.infrastructureRepositoryAdapter.updateInfrastructure(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Infrastructure old = infrastructure(kubeconfig(PUBLIC_SERVER));
        old.setTrusted(false);

        Infrastructure moved = infrastructure(kubeconfig(PUBLIC_SERVER));
        target(moved).setNamespace("other-namespace");
        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, moved).contextWrite(as(platformAdmin())))
                .assertNext(written -> {
                    assertThat(written.isTrusted()).as("the tenant's kubeconfig stays in place").isFalse();
                    assertThat(target(written).isUntrusted()).isTrue();
                })
                .verifyComplete();

        Infrastructure rekeyed = infrastructure(kubeconfig("https://api.platform.example:6443"));
        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, rekeyed).contextWrite(as(platformAdmin())))
                .assertNext(written -> assertThat(written.isTrusted()).as("kubeconfig supplied by the platform").isTrue())
                .verifyComplete();

        Infrastructure inCluster = infrastructure(kubeconfig(PUBLIC_SERVER));
        target(inCluster).setMode("in-cluster");
        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, inCluster).contextWrite(as(platformAdmin())))
                .assertNext(written -> assertThat(written.isTrusted()).as("graal-api's identity").isTrue())
                .verifyComplete();
    }

    @Test
    @DisplayName("(B) two PATCHes by a TENANT_ADMIN (in-cluster, then kubeconfig in another namespace): the platform's kubeconfig is removed from the first one")
    void platformCredentialsNeverSurviveTheSwitchToUntrusted() {
        when(this.infrastructureRepositoryAdapter.findOwnerTenantId("inf-1")).thenReturn(Mono.just("energie-demo"));
        when(this.infrastructureRepositoryAdapter.updateInfrastructure(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Infrastructure platformOwned = infrastructure(SAFE_KUBECONFIG); // set by the platform: trusted

        // PATCH 1: in-cluster mode, null namespace — the JSON Patch sends the kubeconfig back intact.
        Infrastructure first = infrastructure(SAFE_KUBECONFIG);
        target(first).setMode("in-cluster");
        Infrastructure afterFirst = this.manager.updateInfrastructure(this.tenant, platformOwned, first)
                .contextWrite(as(tenantAdmin())).block();
        assertThat(afterFirst.isTrusted()).isFalse();
        assertThat(target(afterFirst).getKubeconfig()).as("platform credentials removed").isNull();

        // PATCH 2: back to a kubeconfig in another namespace — there is nothing left to redirect.
        Infrastructure second = infrastructure(target(afterFirst).getKubeconfig());
        target(second).setMode("kubeconfig");
        target(second).setNamespace("other-namespace");
        Infrastructure afterSecond = this.manager.updateInfrastructure(this.tenant, afterFirst, second)
                .contextWrite(as(tenantAdmin())).block();
        assertThat(afterSecond.isTrusted()).isFalse();
        assertThat(target(afterSecond).getKubeconfig()).isNull();
        assertThat(this.checked).allSatisfy(t -> assertThat(t.getKubeconfig()).isNull());
    }

    @Test
    @DisplayName("deleting an infrastructure that carries warehouses or workloads -> 409 INFRASTRUCTURE_TARGET_IN_USE, nothing is deleted; without workloads -> deleted")
    void anInfrastructureHoldingWorkloadsIsNotDeleted() {
        Infrastructure infrastructure = infrastructure(kubeconfig(PUBLIC_SERVER));
        when(this.infrastructureRepositoryAdapter.findInfrastructureById(any(), eq("inf-1"))).thenReturn(Mono.just(infrastructure));
        when(this.infrastructureRepositoryAdapter.countWorkloads("inf-1")).thenReturn(Mono.just(1L));
        StepVerifier.create(this.manager.deleteInfrastructureById(this.tenant, "inf-1").contextWrite(as(platformAdmin())))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOfSatisfying(graal.systems.core.ConflictException.class,
                        c -> assertThat(c.getError().getCode()).isEqualTo("INFRASTRUCTURE_TARGET_IN_USE")));
        org.mockito.Mockito.verify(this.infrastructureRepositoryAdapter, org.mockito.Mockito.never()).deleteInfrastructure(any(), any());

        when(this.infrastructureRepositoryAdapter.countWorkloads("inf-1")).thenReturn(Mono.just(0L));
        when(this.infrastructureRepositoryAdapter.deleteInfrastructure(any(), any())).thenReturn(Mono.just(true));
        StepVerifier.create(this.manager.deleteInfrastructureById(this.tenant, "inf-1").contextWrite(as(platformAdmin())))
                .expectNextCount(1)
                .verifyComplete();
    }

    @Test
    @DisplayName("2026-11-03: the platform deletes a tenant's PRIVATE infrastructure under that tenant (before: scope of the global ones, 404, orphaned row and kubeconfig)")
    void platformDeletesAPrivateInfrastructureUnderItsTenant() {
        Infrastructure infrastructure = infrastructure(kubeconfig(PUBLIC_SERVER));
        when(this.infrastructureRepositoryAdapter.findInfrastructureById(any(), eq("inf-1"))).thenReturn(Mono.just(infrastructure));
        when(this.infrastructureRepositoryAdapter.findOwnerTenantId("inf-1")).thenReturn(Mono.just(this.tenant.getId()));
        when(this.infrastructureRepositoryAdapter.deleteInfrastructure(any(), any())).thenReturn(Mono.just(true));

        StepVerifier.create(this.manager.deleteInfrastructureById(this.tenant, "inf-1").contextWrite(as(platformAdmin())))
                .expectNextCount(1)
                .verifyComplete();

        verify(this.infrastructureRepositoryAdapter).deleteInfrastructure(eq(this.tenant), any());
    }

    @Test
    @DisplayName("tenant deletion: its PRIVATE infrastructures go under its scope; a global one read along with them is never targeted")
    void tenantDeletionRemovesOnlyItsPrivateInfrastructures() {
        Infrastructure privateNet = infrastructure(kubeconfig(PUBLIC_SERVER));
        privateNet.setType(InfrastructureManager.PRIVATE_TYPE);
        Infrastructure global = infrastructure(kubeconfig(PUBLIC_SERVER));
        global.setId("inf-global");
        global.setType("shared");
        when(this.infrastructureRepositoryAdapter.findInfrastructures(this.tenant)).thenReturn(reactor.core.publisher.Flux.just(privateNet, global));
        when(this.infrastructureRepositoryAdapter.deleteInfrastructure(eq(this.tenant), eq(privateNet))).thenReturn(Mono.just(true));
        when(this.searchOperationAdapter.delete(any(Tenant.class), any())).thenReturn(Mono.empty());

        StepVerifier.create(this.manager.deletePrivateInfrastructuresOfTenant(this.tenant))
                .expectNext(1L)
                .verifyComplete();

        verify(this.infrastructureRepositoryAdapter, never()).deleteInfrastructure(any(), eq(global));
        verify(this.infrastructureRepositoryAdapter, never()).deleteInfrastructure(org.mockito.ArgumentMatchers.isNull(), any());
    }

    @Test
    @DisplayName("the platform deletes a GLOBAL infrastructure under the global scope (repository without tenant), unchanged")
    void platformDeletesAGlobalInfrastructureWithoutTenant() {
        Infrastructure infrastructure = infrastructure(kubeconfig(PUBLIC_SERVER));
        when(this.infrastructureRepositoryAdapter.findInfrastructureById(any(), eq("inf-1"))).thenReturn(Mono.just(infrastructure));
        when(this.infrastructureRepositoryAdapter.deleteInfrastructure(any(), any())).thenReturn(Mono.just(true));

        StepVerifier.create(this.manager.deleteInfrastructureById(this.tenant, "inf-1").contextWrite(as(platformAdmin())))
                .expectNextCount(1)
                .verifyComplete();

        verify(this.infrastructureRepositoryAdapter).deleteInfrastructure(org.mockito.ArgumentMatchers.isNull(), any());
    }

    @Test
    @DisplayName("2026-11-03: the platform edits a tenant's PRIVATE infrastructure under that tenant (before: silent update on the global scope)")
    void platformUpdatesAPrivateInfrastructureUnderItsTenant() {
        Infrastructure old = infrastructure(kubeconfig(PUBLIC_SERVER));
        Infrastructure updated = infrastructure(kubeconfig(PUBLIC_SERVER));
        updated.setName("renommee");
        when(this.infrastructureRepositoryAdapter.findOwnerTenantId("inf-1")).thenReturn(Mono.just(this.tenant.getId()));
        when(this.infrastructureRepositoryAdapter.updateInfrastructure(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));

        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, updated, false).contextWrite(as(platformAdmin())))
                .expectNextCount(1)
                .verifyComplete();

        verify(this.infrastructureRepositoryAdapter).updateInfrastructure(eq(this.tenant), any());
    }

    @Test
    @DisplayName("(D) target moved (namespace) with served workloads -> 409 INFRASTRUCTURE_TARGET_IN_USE; token renewed for the same clusters -> passes")
    void aTargetInUseDoesNotMove() {
        when(this.infrastructureRepositoryAdapter.countWorkloads("inf-1")).thenReturn(Mono.just(2L));
        when(this.infrastructureRepositoryAdapter.updateInfrastructure(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Infrastructure old = infrastructure(kubeconfig(PUBLIC_SERVER));

        Infrastructure moved = infrastructure(kubeconfig(PUBLIC_SERVER));
        target(moved).setNamespace("other-namespace");
        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, moved).contextWrite(as(platformAdmin())))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOfSatisfying(graal.systems.core.ConflictException.class,
                        c -> assertThat(c.getError().getCode()).isEqualTo("INFRASTRUCTURE_TARGET_IN_USE")));

        Infrastructure rotated = infrastructure(kubeconfig(PUBLIC_SERVER).replace("token: redacted", "token: renouvele"));
        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, rotated).contextWrite(as(platformAdmin())))
                .expectNextCount(1)
                .verifyComplete();

        Infrastructure elsewhere = infrastructure(kubeconfig("https://api.other.example:6443"));
        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, elsewhere).contextWrite(as(platformAdmin())))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOf(graal.systems.core.ConflictException.class));
    }

    @Test
    @DisplayName("(G) unknown host or internal address: the SAME reason (no DNS oracle)")
    void unresolvedAndForbiddenHostsShareOneReason() {
        java.util.Set<String> messages = new java.util.HashSet<>();
        for (String server : List.of(PRIVATE_SERVER, "https://unknown.example:6443")) {
            StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure(kubeconfig(server))).contextWrite(as(tenantAdmin())))
                    .verifyErrorSatisfies(e -> {
                        assertError(e, "KUBECONFIG_SERVER_NOT_ALLOWED");
                        messages.add(((InternalException) e).getError().getMessage().replace(server, "<server>"));
                    });
        }
        assertThat(messages).hasSize(1);
    }

    // --- final check of 2026-10-24 -----------------------------------------------------------------

    @Test
    @DisplayName("(1) mode round trip by the platform: in-cluster removes the tenant's kubeconfig, returning to kubeconfig mode without supplying one is not trusted")
    void aModeRoundTripNeverTrustsTheTenantKubeconfig() {
        when(this.infrastructureRepositoryAdapter.updateInfrastructure(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Infrastructure tenantOwned = infrastructure(kubeconfig(PUBLIC_SERVER));
        tenantOwned.setTrusted(false);

        Infrastructure inCluster = infrastructure(kubeconfig(PUBLIC_SERVER)); // the JSON Patch sends the kubeconfig back intact
        target(inCluster).setMode("in-cluster");
        Infrastructure afterInCluster = this.manager.updateInfrastructure(this.tenant, tenantOwned, inCluster)
                .contextWrite(as(platformAdmin())).block();
        assertThat(afterInCluster.isTrusted()).as("graal-api's identity").isTrue();
        assertThat(target(afterInCluster).getKubeconfig()).as("tenant kubeconfig removed").isNull();

        Infrastructure back = infrastructure(target(afterInCluster).getKubeconfig());
        target(back).setMode("kubeconfig");
        Infrastructure afterBack = this.manager.updateInfrastructure(this.tenant, afterInCluster, back)
                .contextWrite(as(platformAdmin())).block();
        assertThat(target(afterBack).getKubeconfig()).isNull();
        assertThat(afterBack.isTrusted()).as("no kubeconfig supplied by the platform").isFalse();

        // Even without the removal (row written before this fix), the tenant's kubeconfig is not trusted.
        Infrastructure legacyInCluster = infrastructure(kubeconfig(PUBLIC_SERVER));
        target(legacyInCluster).setMode("in-cluster");
        Infrastructure backAgain = infrastructure(kubeconfig(PUBLIC_SERVER));
        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, legacyInCluster, backAgain).contextWrite(as(platformAdmin())))
                .assertNext(written -> assertThat(written.isTrusted()).isFalse())
                .verifyComplete();
    }

    @Test
    @DisplayName("(3) loss of trust with served workloads: 409, even for the same clusters")
    void losingTrustCountsAsAMove() {
        when(this.infrastructureRepositoryAdapter.findOwnerTenantId("inf-1")).thenReturn(Mono.just("energie-demo"));
        when(this.infrastructureRepositoryAdapter.countWorkloads("inf-1")).thenReturn(Mono.just(1L));
        Infrastructure old = infrastructure(kubeconfig(PUBLIC_SERVER));
        Infrastructure rotated = infrastructure(kubeconfig(PUBLIC_SERVER).replace("token: redacted", "token: tenant-owned"));

        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, rotated).contextWrite(as(tenantAdmin())))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOfSatisfying(graal.systems.core.ConflictException.class,
                        c -> assertThat(c.getError().getCode()).isEqualTo("INFRASTRUCTURE_TARGET_IN_USE")));
    }

    // --- tooling -----------------------------------------------------------------------------

    private static Infrastructure infrastructure(String kubeconfig) {
        KubernetesTarget target = new KubernetesTarget();
        target.setKubeconfig(kubeconfig);
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId("inf-1");
        infrastructure.setName("ce-cluster");
        infrastructure.setTarget(target);
        return infrastructure;
    }

    private static KubernetesTarget target(Infrastructure infrastructure) {
        return (KubernetesTarget) infrastructure.getTarget();
    }

    private static Context as(InternalAuthentication authentication) {
        return ReactiveSecurityContextHolder.withAuthentication(authentication);
    }

    /** A user of the tenant's realm, administrator of THIS tenant. */
    private InternalAuthentication tenantAdmin() {
        User user = new User();
        user.setId("u-tenant-admin");
        return new InternalAuthentication(this.tenant.getId(), AuthenticationType.USER, user,
                jwt(KC + "/realms/" + this.tenant.getRealm()), null, false, null);
    }

    /** A user resolved in the graal-admin tenant: isAdmin = true. */
    private InternalAuthentication platformAdmin() {
        User user = new User();
        user.setId("u-platform-admin");
        return new InternalAuthentication(this.tenant.getId(), AuthenticationType.USER, user,
                jwt(KC + "/realms/admin"), null, true, null);
    }

    private static Jwt jwt(String issuer) {
        return Jwt.withTokenValue("token")
                .header("alg", "RS256")
                .issuer(issuer)
                .subject("sub")
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(300))
                .build();
    }

    /**
     * The real {@link AbstractRbacService} (it is what decides "platform or not"), whose assignments in the
     * database are replaced by "everything is granted" ({@code granted}): the case of a
     * TENANT_ADMIN, who holds all the permissions of their tenant — or "nothing" for a member.
     */
    private static final class ConfigurableRbacService extends AbstractRbacService {
        boolean granted = true;

        @Override
        public Mono<Boolean> hasPermission(Tenant tenant, Scope scope, String principalType, String principalId) {
            return Mono.just(this.granted);
        }

        @Override
        public Mono<Void> assign(Tenant tenant, String roleId, String principalType, String principalId, String resourceType, String resourceId) {
            return Mono.empty();
        }
    }
}
