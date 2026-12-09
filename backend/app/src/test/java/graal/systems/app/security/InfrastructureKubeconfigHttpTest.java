package graal.systems.app.security;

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
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.Infrastructure;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.app.errors.InternalErrorWebExceptionHandler;
import graal.systems.system.domain.InfrastructureManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.web.WebProperties;
import org.springframework.boot.webflux.error.DefaultErrorAttributes;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.HandlerStrategies;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.WebFilter;
import org.springframework.web.reactive.handler.WebFluxResponseStatusExceptionHandler;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicReference;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * R0.4 (revue du 2026-09-28) puis règle du 2026-10-23, en HTTP : le vrai {@link InfrastructureManager},
 * le vrai {@link AbstractRbacService} et le gestionnaire d'erreurs du module {@code system}. Un admin de
 * locataire qui PATCHe le kubeconfig d'une infrastructure partagée recoit <strong>403</strong>, et
 * <strong>400 {@code KUBECONFIG_SERVER_NOT_ALLOWED}</strong> s'il vise un apiserver interne ; l'admin de
 * plateforme recoit <strong>400 {@code INVALID_KUBECONFIG}</strong> pour un exec-plugin ou un {@code file:}.
 */
class InfrastructureKubeconfigHttpTest {

    private static final String KC = "http://localhost:8089";
    private static final String EXEC = "users: [{name: u, user: {exec: {command: /bin/sh, args: [-c, id]}}}]";

    private final Tenant tenant = new Tenant();
    private final AtomicReference<InternalAuthentication> caller = new AtomicReference<>();
    private InfrastructureRepositoryAdapter repository;
    private WebTestClient client;

    @BeforeEach
    void setUp() throws Exception {
        this.tenant.setId("energie-demo");
        this.tenant.setRealm("energie-demo");

        this.repository = mock(InfrastructureRepositoryAdapter.class);
        InfrastructureManager manager = new InfrastructureManager(this.repository, null, Collections.emptyList(),
                null, null, new DefaultInstantFactory(), new TenantWideRbacService());

        RouterFunction<ServerResponse> routes = RouterFunctions.route()
                .POST("/api/v1/infrastructures", request -> request.bodyToMono(String.class)
                        .flatMap(kubeconfig -> manager.createInfrastructure(this.tenant, infrastructure(kubeconfig)))
                        .flatMap(i -> ServerResponse.status(HttpStatus.CREATED).bodyValue(i.getId())))
                .PATCH("/api/v1/infrastructures/{id}", request -> request.bodyToMono(String.class)
                        .flatMap(kubeconfig -> manager.updateInfrastructure(this.tenant, infrastructure(null), infrastructure(kubeconfig)))
                        .flatMap(i -> ServerResponse.ok().bodyValue(i.getId())))
                .build();

        StaticApplicationContext context = new StaticApplicationContext();
        context.refresh();
        InternalErrorWebExceptionHandler handler = new InternalErrorWebExceptionHandler(
                new DefaultErrorAttributes(), new WebProperties(), context, ServerCodecConfigurer.create());
        handler.afterPropertiesSet();

        WebFilter authentication = (exchange, chain) -> chain.filter(exchange)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(this.caller.get()));

        this.client = WebTestClient.bindToRouterFunction(routes)
                .webFilter(authentication)
                // Comme dans l'application : les gestionnaires des modules (-2) laissent passer une
                // ResponseStatusException, que le WebFluxResponseStatusExceptionHandler de WebFlux rend.
                .handlerStrategies(HandlerStrategies.builder().exceptionHandler(handler)
                        .exceptionHandler(new WebFluxResponseStatusExceptionHandler()).build())
                .build();
    }

    @Test
    @DisplayName("TENANT_ADMIN : POST /infrastructures avec un kubeconfig vers un apiserver interne -> 400 KUBECONFIG_SERVER_NOT_ALLOWED, rien n'est ecrit")
    void tenantAdminCreatingAKubeconfigOnAnInternalServerGets400() {
        this.caller.set(tenantAdmin());
        this.client.post().uri("/api/v1/infrastructures")
                .bodyValue("apiVersion: v1\nkind: Config\nclusters: [{name: c, cluster: {server: 'https://10.43.0.1:443'}}]\n")
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody().jsonPath("$.code").isEqualTo("KUBECONFIG_SERVER_NOT_ALLOWED");
        verifyNoInteractions(this.repository);
    }

    @Test
    @DisplayName("TENANT_ADMIN : PATCH du kubeconfig d'une infrastructure PARTAGEE -> 403, rien n'est ecrit")
    void tenantAdminPatchingTheKubeconfigOfASharedInfrastructureGets403() {
        this.caller.set(tenantAdmin());
        when(this.repository.findOwnerTenantId("inf-1")).thenReturn(Mono.just(""));
        this.client.patch().uri("/api/v1/infrastructures/inf-1").bodyValue("apiVersion: v1\nkind: Config\n")
                .exchange()
                .expectStatus().isForbidden();
        verify(this.repository, never()).updateInfrastructure(any(), any());
    }

    @Test
    @DisplayName("admin plateforme : kubeconfig a exec-plugin -> 400 INVALID_KUBECONFIG")
    void platformAdminWithExecGets400() {
        this.caller.set(platformAdmin());
        this.client.post().uri("/api/v1/infrastructures").bodyValue(EXEC)
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody().jsonPath("$.code").isEqualTo("INVALID_KUBECONFIG");
        verifyNoInteractions(this.repository);
    }

    @Test
    @DisplayName("admin plateforme : file:/etc/passwd -> 400 INVALID_KUBECONFIG, jamais lu")
    void platformAdminWithAFileLocationGets400() {
        this.caller.set(platformAdmin());
        this.client.post().uri("/api/v1/infrastructures").bodyValue("file:/etc/passwd")
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.code").isEqualTo("INVALID_KUBECONFIG")
                .jsonPath("$.message").value(m -> org.assertj.core.api.Assertions.assertThat((String) m).doesNotContain("root:"));
        verifyNoInteractions(this.repository);
    }

    @Test
    @DisplayName("admin plateforme : kubeconfig en ligne sain -> 201")
    void platformAdminWithASafeKubeconfigGets201() {
        this.caller.set(platformAdmin());
        when(this.repository.createInfrastructure(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        this.client.post().uri("/api/v1/infrastructures")
                .bodyValue("apiVersion: v1\nkind: Config\nusers: [{name: u, user: {token: redacted}}]\n")
                .exchange()
                .expectStatus().isCreated();
    }

    private static Infrastructure infrastructure(String kubeconfig) {
        KubernetesTarget target = new KubernetesTarget();
        target.setKubeconfig(kubeconfig);
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId("inf-1");
        infrastructure.setName("ce-cluster");
        infrastructure.setTarget(target);
        return infrastructure;
    }

    private InternalAuthentication tenantAdmin() {
        User user = new User();
        user.setId("u-tenant-admin");
        return new InternalAuthentication(this.tenant.getId(), AuthenticationType.USER, user,
                jwt(KC + "/realms/" + this.tenant.getRealm()), null, false, null);
    }

    private InternalAuthentication platformAdmin() {
        User user = new User();
        user.setId("u-platform-admin");
        return new InternalAuthentication(this.tenant.getId(), AuthenticationType.USER, user,
                jwt(KC + "/realms/admin"), null, true, null);
    }

    private static Jwt jwt(String issuer) {
        return Jwt.withTokenValue("token").header("alg", "RS256").issuer(issuer).subject("sub")
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(300)).build();
    }

    /** Un TENANT_ADMIN porte toutes les permissions de son locataire : tout est accorde en base. */
    private static final class TenantWideRbacService extends AbstractRbacService {
        @Override
        public Mono<Boolean> hasPermission(Tenant tenant, Scope scope, String principalType, String principalId) {
            return Mono.just(true);
        }

        @Override
        public Mono<Void> assign(Tenant tenant, String roleId, String principalType, String principalId, String resourceType, String resourceId) {
            return Mono.empty();
        }
    }
}
