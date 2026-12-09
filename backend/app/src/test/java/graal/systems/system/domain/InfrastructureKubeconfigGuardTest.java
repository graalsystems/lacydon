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
 * R0.4 (revue du 2026-09-28) puis règle du 2026-10-23 : qui pose un kubeconfig, vers quel apiserver,
 * dans quel namespace. L'administrateur de la PLATEFORME pose tout kubeconfig sain ; un administrateur
 * de LOCATAIRE, seulement sur une infrastructure privée de son locataire et vers un apiserver public ou
 * de la liste blanche ; personne avec un exec-plugin. Les droits du kubeconfig sont vérifiés avant
 * l'écriture (sauf {@code skip_check}, plateforme seule).
 */
@ExtendWith(MockitoExtension.class)
class InfrastructureKubeconfigGuardTest {

    private static final String KC = "http://localhost:8089";

    /** Un apiserver public (adresse résolue par le faux DNS ci-dessous). */
    static final String PUBLIC_SERVER = "https://api.cluster.example:6443";
    /** Un apiserver du réseau interne (RFC 1918). */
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

    /** Un faux DNS : aucune requête réseau dans ce test. */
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
        // Contre-revue (D) : par défaut, aucune charge servie sur l'infrastructure.
        org.mockito.Mockito.lenient().when(this.infrastructureRepositoryAdapter.countWorkloads(any())).thenReturn(Mono.just(0L));
        // Par défaut, une infrastructure globale (propriétaire vide).
        org.mockito.Mockito.lenient().when(this.infrastructureRepositoryAdapter.findOwnerTenantId(any())).thenReturn(Mono.just(""));
    }

    static InfrastructureCheck ready(boolean networkPolicies) {
        return new InfrastructureCheck("equipe-data", PUBLIC_SERVER, List.of(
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

    // --- administrateur de locataire -------------------------------------------------------------

    @Test
    @DisplayName("TENANT_ADMIN : infrastructure privée vers un apiserver PUBLIC, namespace choisi -> écrite, droits vérifiés")
    void tenantAdminCreatesAPrivateInfrastructureOnAPublicServer() {
        tenantMayCreate();
        Infrastructure infrastructure = infrastructure(kubeconfig(PUBLIC_SERVER));
        target(infrastructure).setNamespace("equipe-data");

        StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure).contextWrite(as(tenantAdmin())))
                .assertNext(created -> assertThat(created.getType()).isEqualTo(InfrastructureManager.PRIVATE_TYPE))
                .verifyComplete();
        assertThat(this.checked).singleElement().satisfies(t -> assertThat(t.getNamespace()).isEqualTo("equipe-data"));
        verify(this.infrastructureRepositoryAdapter).createInfrastructure(this.tenant, infrastructure);
    }

    @Test
    @DisplayName("TENANT_ADMIN : apiserver du réseau interne hors liste blanche -> 400 KUBECONFIG_SERVER_NOT_ALLOWED, rien n'est écrit ni joint")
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
    @DisplayName("TENANT_ADMIN : apiserver interne MAIS dans graal.infrastructures.kubeconfig.allowed-servers -> accepté")
    void tenantAdminMayUseAnAllowListedServer() {
        tenantMayCreate();
        this.manager.setKubeconfigServerPolicy(new KubeconfigServerPolicy(" https://autre:443, " + PRIVATE_SERVER + "/ ",
                InfrastructureKubeconfigGuardTest::resolve));

        StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure(SAFE_KUBECONFIG)).contextWrite(as(tenantAdmin())))
                .expectNextCount(1)
                .verifyComplete();
        assertThat(this.checked).hasSize(1);
    }

    @Test
    @DisplayName("TENANT_ADMIN : http:// ou adresse avec identifiants -> 400 KUBECONFIG_SERVER_NOT_ALLOWED")
    void tenantAdminNeedsHttpsWithoutCredentials() {
        for (String server : List.of("http://api.cluster.example:6443", "https://u:p@api.cluster.example:6443", "https://169.254.169.254")) {
            StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure(kubeconfig(server))).contextWrite(as(tenantAdmin())))
                    .verifyErrorSatisfies(e -> assertError(e, "KUBECONFIG_SERVER_NOT_ALLOWED"));
        }
        verifyNoInteractions(this.infrastructureRepositoryAdapter);
    }

    @Test
    @DisplayName("TENANT_ADMIN : PATCH du kubeconfig d'une infrastructure PARTAGÉE -> 403 KUBECONFIG_PLATFORM_ADMIN_ONLY, rien n'est écrit")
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
    @DisplayName("TENANT_ADMIN : PATCH du kubeconfig de SON infrastructure privée vers un apiserver public -> écrit")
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
    @DisplayName("TENANT_ADMIN : changer SEULEMENT le namespace ou le contexte d'identifiants posés par la plateforme -> 400 KUBECONFIG_REQUIRED")
    void tenantAdminCannotRedirectPlatformCredentials() {
        when(this.infrastructureRepositoryAdapter.findOwnerTenantId("inf-1")).thenReturn(Mono.just("energie-demo"));
        for (boolean namespace : List.of(true, false)) {
            Infrastructure old = infrastructure(kubeconfig(PUBLIC_SERVER));
            Infrastructure patched = infrastructure(kubeconfig(PUBLIC_SERVER));
            if (namespace) {
                target(patched).setNamespace("autre-namespace");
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
    @DisplayName("TENANT_ADMIN : changer le namespace de SON kubeconfig (infrastructure déjà non fiable) -> écrit, toujours non fiable")
    void tenantAdminMayMoveItsOwnKubeconfig() {
        when(this.infrastructureRepositoryAdapter.findOwnerTenantId("inf-1")).thenReturn(Mono.just("energie-demo"));
        when(this.infrastructureRepositoryAdapter.updateInfrastructure(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Infrastructure old = infrastructure(kubeconfig(PUBLIC_SERVER));
        old.setTrusted(false);
        Infrastructure patched = infrastructure(kubeconfig(PUBLIC_SERVER));
        patched.setTrusted(true); // un corps ne pose JAMAIS trusted : recalculé
        target(patched).setNamespace("autre-namespace");

        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, patched).contextWrite(as(tenantAdmin())))
                .assertNext(written -> {
                    assertThat(written.isTrusted()).isFalse();
                    assertThat(target(written).isUntrusted()).isTrue();
                })
                .verifyComplete();
        assertThat(this.checked).singleElement().satisfies(t -> assertThat(t.isUntrusted()).as("client épinglé à la vérification").isTrue());
    }

    @Test
    @DisplayName("TENANT_ADMIN : son kubeconfig (non fiable) qui vise un apiserver interne, namespace changé -> 400 KUBECONFIG_SERVER_NOT_ALLOWED")
    void tenantAdminCannotMoveAnInternalKubeconfig() {
        when(this.infrastructureRepositoryAdapter.findOwnerTenantId("inf-1")).thenReturn(Mono.just("energie-demo"));
        Infrastructure old = infrastructure(SAFE_KUBECONFIG);
        old.setTrusted(false);
        Infrastructure patched = infrastructure(SAFE_KUBECONFIG);
        target(patched).setNamespace("autre-namespace");

        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, patched).contextWrite(as(tenantAdmin())))
                .verifyErrorSatisfies(e -> assertError(e, "KUBECONFIG_SERVER_NOT_ALLOWED"));
        verify(this.infrastructureRepositoryAdapter, never()).updateInfrastructure(any(), any());
    }

    @Test
    @DisplayName("private_tenant_id : la plateforme écrit une infra de confiance PRIVÉE à ce locataire (ligne du locataire cible, type private, trusted, ni quota ni rôle)")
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
    @DisplayName("private_tenant_id : un administrateur de locataire -> 403 PRIVATE_TENANT_PLATFORM_ADMIN_ONLY, rien n'est joint ni écrit")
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
    @DisplayName("private_tenant_id : meme avec TENANT_ADMIN accorde et pour SON propre locataire -> 403, seul l'administrateur de la plateforme")
    void aTenantAdminWithTheTenantRightCannotCreateAPrivateInfrastructureEvenForHisOwnTenant() {
        StepVerifier.create(this.manager.createPrivateInfrastructure(this.tenant, this.tenant, infrastructure(kubeconfig(PUBLIC_SERVER)), false)
                        .contextWrite(as(tenantAdmin())))
                .verifyErrorSatisfies(e -> assertForbidden(e, InfrastructureManager.PRIVATE_TENANT_PLATFORM_ADMIN_ONLY));
        assertThat(this.checked).isEmpty();
        verifyNoInteractions(this.infrastructureRepositoryAdapter);
    }

    @Test
    @DisplayName("trusted : faux après une cible écrite par un TENANT_ADMIN, vrai par la plateforme, inchangé sans changement de cible")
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
        described.setDescription("APRES");
        when(this.infrastructureRepositoryAdapter.updateInfrastructure(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, described).contextWrite(as(tenantAdmin())))
                .assertNext(written -> assertThat(written.isTrusted()).as("celui de la ligne").isFalse())
                .verifyComplete();
    }

    @Test
    @DisplayName("TENANT_ADMIN : l'identité de graal-api (in-cluster) vers un autre namespace -> 403")
    void tenantAdminCannotPointGraalApiItselfElsewhere() {
        Infrastructure infrastructure = infrastructure(null);
        target(infrastructure).setMode("in-cluster");
        target(infrastructure).setNamespace("graal");

        StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure).contextWrite(as(tenantAdmin())))
                .verifyErrorSatisfies(e -> assertForbidden(e, InfrastructureManager.KUBECONFIG_PLATFORM_ADMIN_ONLY));
        verifyNoInteractions(this.infrastructureRepositoryAdapter);
    }

    @Test
    @DisplayName("un membre sans TENANT_ADMIN -> 403 KUBECONFIG_TENANT_ADMIN_ONLY")
    void aMemberCannotSetAKubeconfig() {
        this.rbac.granted = false;

        StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure(kubeconfig(PUBLIC_SERVER))).contextWrite(as(tenantAdmin())))
                .verifyErrorSatisfies(e -> assertForbidden(e, InfrastructureManager.KUBECONFIG_TENANT_ADMIN_ONLY));
        verifyNoInteractions(this.infrastructureRepositoryAdapter);
    }

    @Test
    @DisplayName("un TENANT_ADMIN modifie encore le reste d'une infrastructure (cible inchangée), sans vérification")
    void tenantAdminCanStillPatchOtherFields() {
        Infrastructure old = infrastructure(null);
        target(old).setMode("in-cluster");
        Infrastructure patched = infrastructure(null);
        target(patched).setMode("in-cluster");
        patched.setDescription("APRES");
        when(this.infrastructureRepositoryAdapter.updateInfrastructure(any(), any())).thenReturn(Mono.just(patched));

        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, patched)
                        .contextWrite(as(tenantAdmin())))
                .expectNext(patched)
                .verifyComplete();
        verify(this.infrastructureRepositoryAdapter).updateInfrastructure(this.tenant, patched);
        assertThat(this.checked).isEmpty();
    }

    @Test
    @DisplayName("TENANT_ADMIN : ?skip_check=true -> 403 SKIP_CHECK_PLATFORM_ADMIN_ONLY")
    void tenantAdminCannotSkipTheCheck() {
        StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure(kubeconfig(PUBLIC_SERVER)), true)
                        .contextWrite(as(tenantAdmin())))
                .verifyErrorSatisfies(e -> assertForbidden(e, InfrastructureManager.SKIP_CHECK_PLATFORM_ADMIN_ONLY));
        verifyNoInteractions(this.infrastructureRepositoryAdapter);
    }

    // --- tous -------------------------------------------------------------------------------------

    @Test
    @DisplayName("namespace hors DNS-1123 -> 400 INFRASTRUCTURE_NAMESPACE_INVALID, même pour la plateforme")
    void anInvalidNamespaceIsRefused() {
        for (String namespace : List.of("Graal_Run", "-run", "a".repeat(64), "run.equipe")) {
            Infrastructure infrastructure = infrastructure(kubeconfig(PUBLIC_SERVER));
            target(infrastructure).setNamespace(namespace);
            StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure).contextWrite(as(platformAdmin())))
                    .verifyErrorSatisfies(e -> assertError(e, "INFRASTRUCTURE_NAMESPACE_INVALID"));
        }
        verifyNoInteractions(this.infrastructureRepositoryAdapter);
        assertThat(this.checked).isEmpty();
    }

    @Test
    @DisplayName("droits insuffisants -> 400 KUBECONFIG_INSUFFICIENT_RIGHTS qui liste les droits requis manquants, rien n'est écrit")
    void insufficientRightsAreRefused() {
        this.checkResult = ready(false);

        StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure(kubeconfig(PUBLIC_SERVER))).contextWrite(as(platformAdmin())))
                .verifyErrorSatisfies(e -> {
                    assertError(e, "KUBECONFIG_INSUFFICIENT_RIGHTS");
                    assertThat(((InternalException) e).getError().getMessage())
                            .contains("equipe-data").contains("create networkpolicies.networking.k8s.io")
                            .doesNotContain("deployments").doesNotContain("redacted");
                });
        verifyNoInteractions(this.infrastructureRepositoryAdapter);
    }

    @Test
    @DisplayName("contexte nommé absent du kubeconfig -> 400 INVALID_KUBECONFIG")
    void anUndeclaredContextIsRefused() {
        Infrastructure infrastructure = infrastructure(kubeconfig(PUBLIC_SERVER));
        target(infrastructure).setContext("prod");

        StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure).contextWrite(as(platformAdmin())))
                .verifyErrorSatisfies(e -> {
                    assertError(e, "INVALID_KUBECONFIG");
                    assertThat(((InternalException) e).getError().getMessage()).contains("context 'prod'");
                });
    }

    // --- administrateur de plateforme -------------------------------------------------------------

    @Test
    @DisplayName("l'administrateur plateforme avec un kubeconfig a exec-plugin recoit 400 INVALID_KUBECONFIG")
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
    @DisplayName("l'administrateur plateforme ne fait plus lire file:/etc/passwd : 400, jamais de lecture")
    void platformAdminCannotPointAtAFile() {
        StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure("file:/etc/passwd"))
                        .contextWrite(as(platformAdmin())))
                .verifyErrorSatisfies(e -> assertThat(e)
                        .isInstanceOfSatisfying(InternalException.class,
                                i -> assertThat(i.getError().getCode()).isEqualTo("INVALID_KUBECONFIG")));
        verifyNoInteractions(this.infrastructureRepositoryAdapter);
    }

    @Test
    @DisplayName("l'administrateur plateforme pose un kubeconfig en ligne sain (base64:), apiserver interne compris, droits vérifiés")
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
    @DisplayName("l'administrateur plateforme : ?skip_check=true écrit sans joindre l'apiserver")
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
    @DisplayName("check : TENANT_ADMIN sur une infrastructure partagée -> 403 ; sur la sienne -> le résultat ; plateforme -> le résultat")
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
    @DisplayName("check : un membre sans droit d'édition -> refusé, l'apiserver n'est pas joint")
    void checkWithoutTheEditRightIsRefused() {
        this.rbac.granted = false;
        when(this.infrastructureRepositoryAdapter.findInfrastructureById(this.tenant, "inf-1")).thenReturn(Mono.just(infrastructure(kubeconfig(PUBLIC_SERVER))));

        StepVerifier.create(this.manager.checkInfrastructure(this.tenant, "inf-1").contextWrite(as(tenantAdmin())))
                .expectError()
                .verify();
        assertThat(this.checked).isEmpty();
    }

    @Test
    @DisplayName("check : infrastructure inconnue -> vide (404) AVANT tout contrôle de droit ou de propriétaire")
    void checkOfAnUnknownInfrastructureIsEmptyFirst() {
        when(this.infrastructureRepositoryAdapter.findInfrastructureById(this.tenant, "inconnue")).thenReturn(Mono.empty());

        StepVerifier.create(this.manager.checkInfrastructure(this.tenant, "inconnue").contextWrite(as(tenantAdmin())))
                .verifyComplete();
        verify(this.infrastructureRepositoryAdapter, never()).findOwnerTenantId(any());
        assertThat(this.checked).isEmpty();
    }

    @Test
    @DisplayName("check : TENANT_ADMIN sur sa cible in-cluster (identité de graal-api) -> 403 ; la plateforme -> le résultat")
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
    @DisplayName("contexte hors mode kubeconfig : ignoré (aucun contrôle, aucune vérification)")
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

    // --- contre-revue du 2026-10-24 ----------------------------------------------------------------

    @Test
    @DisplayName("(A) plateforme : changer SEULEMENT le namespace d'une infrastructure non fiable la garde non fiable ; fournir le kubeconfig ou in-cluster la rend fiable")
    void thePlatformRestoresTrustOnlyWithItsOwnCredentials() {
        when(this.infrastructureRepositoryAdapter.updateInfrastructure(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Infrastructure old = infrastructure(kubeconfig(PUBLIC_SERVER));
        old.setTrusted(false);

        Infrastructure moved = infrastructure(kubeconfig(PUBLIC_SERVER));
        target(moved).setNamespace("autre-namespace");
        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, moved).contextWrite(as(platformAdmin())))
                .assertNext(written -> {
                    assertThat(written.isTrusted()).as("le kubeconfig du locataire reste en place").isFalse();
                    assertThat(target(written).isUntrusted()).isTrue();
                })
                .verifyComplete();

        Infrastructure rekeyed = infrastructure(kubeconfig("https://api.plateforme.example:6443"));
        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, rekeyed).contextWrite(as(platformAdmin())))
                .assertNext(written -> assertThat(written.isTrusted()).as("kubeconfig fourni par la plateforme").isTrue())
                .verifyComplete();

        Infrastructure inCluster = infrastructure(kubeconfig(PUBLIC_SERVER));
        target(inCluster).setMode("in-cluster");
        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, inCluster).contextWrite(as(platformAdmin())))
                .assertNext(written -> assertThat(written.isTrusted()).as("identité de graal-api").isTrue())
                .verifyComplete();
    }

    @Test
    @DisplayName("(B) deux PATCH d'un TENANT_ADMIN (in-cluster, puis kubeconfig dans un autre namespace) : le kubeconfig de la plateforme est retiré dès le premier")
    void platformCredentialsNeverSurviveTheSwitchToUntrusted() {
        when(this.infrastructureRepositoryAdapter.findOwnerTenantId("inf-1")).thenReturn(Mono.just("energie-demo"));
        when(this.infrastructureRepositoryAdapter.updateInfrastructure(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Infrastructure platformOwned = infrastructure(SAFE_KUBECONFIG); // posé par la plateforme : fiable

        // PATCH 1 : mode in-cluster, namespace nul — le JSON Patch renvoie le kubeconfig intact.
        Infrastructure first = infrastructure(SAFE_KUBECONFIG);
        target(first).setMode("in-cluster");
        Infrastructure afterFirst = this.manager.updateInfrastructure(this.tenant, platformOwned, first)
                .contextWrite(as(tenantAdmin())).block();
        assertThat(afterFirst.isTrusted()).isFalse();
        assertThat(target(afterFirst).getKubeconfig()).as("identifiants de la plateforme retirés").isNull();

        // PATCH 2 : retour en kubeconfig dans un autre namespace — il n'y a plus rien à rediriger.
        Infrastructure second = infrastructure(target(afterFirst).getKubeconfig());
        target(second).setMode("kubeconfig");
        target(second).setNamespace("autre-namespace");
        Infrastructure afterSecond = this.manager.updateInfrastructure(this.tenant, afterFirst, second)
                .contextWrite(as(tenantAdmin())).block();
        assertThat(afterSecond.isTrusted()).isFalse();
        assertThat(target(afterSecond).getKubeconfig()).isNull();
        assertThat(this.checked).allSatisfy(t -> assertThat(t.getKubeconfig()).isNull());
    }

    @Test
    @DisplayName("supprimer une infrastructure qui porte des entrepôts ou des charges -> 409 INFRASTRUCTURE_TARGET_IN_USE, rien n'est supprimé ; sans charge -> supprimée")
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
    @DisplayName("2026-11-03 : la plateforme supprime l'infrastructure PRIVÉE d'un locataire sous ce locataire (avant : périmètre des globales, 404, ligne et kubeconfig orphelins)")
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
    @DisplayName("suppression du locataire : ses infrastructures PRIVÉES partent sous son périmètre ; une globale lue avec elles n'est jamais visée")
    void tenantDeletionRemovesOnlyItsPrivateInfrastructures() {
        Infrastructure prive = infrastructure(kubeconfig(PUBLIC_SERVER));
        prive.setType(InfrastructureManager.PRIVATE_TYPE);
        Infrastructure globale = infrastructure(kubeconfig(PUBLIC_SERVER));
        globale.setId("inf-globale");
        globale.setType("shared");
        when(this.infrastructureRepositoryAdapter.findInfrastructures(this.tenant)).thenReturn(reactor.core.publisher.Flux.just(prive, globale));
        when(this.infrastructureRepositoryAdapter.deleteInfrastructure(eq(this.tenant), eq(prive))).thenReturn(Mono.just(true));
        when(this.searchOperationAdapter.delete(any(Tenant.class), any())).thenReturn(Mono.empty());

        StepVerifier.create(this.manager.deletePrivateInfrastructuresOfTenant(this.tenant))
                .expectNext(1L)
                .verifyComplete();

        verify(this.infrastructureRepositoryAdapter, never()).deleteInfrastructure(any(), eq(globale));
        verify(this.infrastructureRepositoryAdapter, never()).deleteInfrastructure(org.mockito.ArgumentMatchers.isNull(), any());
    }

    @Test
    @DisplayName("la plateforme supprime une infrastructure GLOBALE sous le périmètre des globales (dépôt sans locataire), inchangé")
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
    @DisplayName("2026-11-03 : la plateforme modifie l'infrastructure PRIVÉE d'un locataire sous ce locataire (avant : update muet sur le périmètre des globales)")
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
    @DisplayName("(D) cible déplacée (namespace) avec des charges servies -> 409 INFRASTRUCTURE_TARGET_IN_USE ; jeton renouvelé pour les mêmes clusters -> passe")
    void aTargetInUseDoesNotMove() {
        when(this.infrastructureRepositoryAdapter.countWorkloads("inf-1")).thenReturn(Mono.just(2L));
        when(this.infrastructureRepositoryAdapter.updateInfrastructure(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Infrastructure old = infrastructure(kubeconfig(PUBLIC_SERVER));

        Infrastructure moved = infrastructure(kubeconfig(PUBLIC_SERVER));
        target(moved).setNamespace("autre-namespace");
        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, moved).contextWrite(as(platformAdmin())))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOfSatisfying(graal.systems.core.ConflictException.class,
                        c -> assertThat(c.getError().getCode()).isEqualTo("INFRASTRUCTURE_TARGET_IN_USE")));

        Infrastructure rotated = infrastructure(kubeconfig(PUBLIC_SERVER).replace("token: redacted", "token: renouvele"));
        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, rotated).contextWrite(as(platformAdmin())))
                .expectNextCount(1)
                .verifyComplete();

        Infrastructure elsewhere = infrastructure(kubeconfig("https://api.autre.example:6443"));
        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, elsewhere).contextWrite(as(platformAdmin())))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOf(graal.systems.core.ConflictException.class));
    }

    @Test
    @DisplayName("(G) hôte inconnu ou adresse interne : la MÊME raison (pas d'oracle DNS)")
    void unresolvedAndForbiddenHostsShareOneReason() {
        java.util.Set<String> messages = new java.util.HashSet<>();
        for (String server : List.of(PRIVATE_SERVER, "https://inconnu.example:6443")) {
            StepVerifier.create(this.manager.createInfrastructure(this.tenant, infrastructure(kubeconfig(server))).contextWrite(as(tenantAdmin())))
                    .verifyErrorSatisfies(e -> {
                        assertError(e, "KUBECONFIG_SERVER_NOT_ALLOWED");
                        messages.add(((InternalException) e).getError().getMessage().replace(server, "<server>"));
                    });
        }
        assertThat(messages).hasSize(1);
    }

    // --- vérification finale du 2026-10-24 ---------------------------------------------------------

    @Test
    @DisplayName("(1) aller-retour de mode par la plateforme : in-cluster retire le kubeconfig du locataire, le retour en kubeconfig sans en fournir n'est pas de confiance")
    void aModeRoundTripNeverTrustsTheTenantKubeconfig() {
        when(this.infrastructureRepositoryAdapter.updateInfrastructure(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Infrastructure tenantOwned = infrastructure(kubeconfig(PUBLIC_SERVER));
        tenantOwned.setTrusted(false);

        Infrastructure inCluster = infrastructure(kubeconfig(PUBLIC_SERVER)); // le JSON Patch renvoie le kubeconfig intact
        target(inCluster).setMode("in-cluster");
        Infrastructure afterInCluster = this.manager.updateInfrastructure(this.tenant, tenantOwned, inCluster)
                .contextWrite(as(platformAdmin())).block();
        assertThat(afterInCluster.isTrusted()).as("identité de graal-api").isTrue();
        assertThat(target(afterInCluster).getKubeconfig()).as("kubeconfig du locataire retiré").isNull();

        Infrastructure back = infrastructure(target(afterInCluster).getKubeconfig());
        target(back).setMode("kubeconfig");
        Infrastructure afterBack = this.manager.updateInfrastructure(this.tenant, afterInCluster, back)
                .contextWrite(as(platformAdmin())).block();
        assertThat(target(afterBack).getKubeconfig()).isNull();
        assertThat(afterBack.isTrusted()).as("aucun kubeconfig fourni par la plateforme").isFalse();

        // Même sans le retrait (ligne écrite avant ce correctif), le kubeconfig du locataire n'est pas de confiance.
        Infrastructure legacyInCluster = infrastructure(kubeconfig(PUBLIC_SERVER));
        target(legacyInCluster).setMode("in-cluster");
        Infrastructure backAgain = infrastructure(kubeconfig(PUBLIC_SERVER));
        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, legacyInCluster, backAgain).contextWrite(as(platformAdmin())))
                .assertNext(written -> assertThat(written.isTrusted()).isFalse())
                .verifyComplete();
    }

    @Test
    @DisplayName("(3) perte de confiance avec des charges servies : 409, même pour les mêmes clusters")
    void losingTrustCountsAsAMove() {
        when(this.infrastructureRepositoryAdapter.findOwnerTenantId("inf-1")).thenReturn(Mono.just("energie-demo"));
        when(this.infrastructureRepositoryAdapter.countWorkloads("inf-1")).thenReturn(Mono.just(1L));
        Infrastructure old = infrastructure(kubeconfig(PUBLIC_SERVER));
        Infrastructure rotated = infrastructure(kubeconfig(PUBLIC_SERVER).replace("token: redacted", "token: du-locataire"));

        StepVerifier.create(this.manager.updateInfrastructure(this.tenant, old, rotated).contextWrite(as(tenantAdmin())))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOfSatisfying(graal.systems.core.ConflictException.class,
                        c -> assertThat(c.getError().getCode()).isEqualTo("INFRASTRUCTURE_TARGET_IN_USE")));
    }

    // --- outillage -----------------------------------------------------------------------------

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

    /** Un utilisateur du realm du locataire, administrateur de CE locataire. */
    private InternalAuthentication tenantAdmin() {
        User user = new User();
        user.setId("u-tenant-admin");
        return new InternalAuthentication(this.tenant.getId(), AuthenticationType.USER, user,
                jwt(KC + "/realms/" + this.tenant.getRealm()), null, false, null);
    }

    /** Un utilisateur resolu dans le locataire graal-admin : isAdmin = vrai. */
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
     * Le vrai {@link AbstractRbacService} (c'est lui qui decide « plateforme ou non »), dont les
     * affectations en base sont remplacees par « tout est accorde » ({@code granted}) : le cas d'un
     * TENANT_ADMIN, qui porte toutes les permissions de son locataire — ou « rien » pour un membre.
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
