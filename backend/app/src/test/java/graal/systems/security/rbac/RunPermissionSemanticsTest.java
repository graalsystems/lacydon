package graal.systems.security.rbac;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * La difference entre {@code doIfAnyPermissions} et {@code doIfAllPermissions}, et pourquoi
 * lancer un job a besoin de la premiere.
 *
 * <h2>Le defaut mesure</h2>
 * <p>{@code JobManager.createRunForJob} et {@code WorkflowManager.createRunForWorkflow}
 * utilisaient {@code doIfAllPermissions} : {@code /run/create} sur le PROJET
 * <strong>et</strong> sur le JOB. <strong>Aucun role du catalogue seede ne satisfait les deux</strong> :
 * {@code Project Owner} porte {@code /run/*} sur son projet et rien sur un job qu'il n'a pas cree,
 * {@code Job Owner} porte {@code /run/*} sur SON job et rien sur le projet. Seul un
 * {@code Tenant Administrator} passait — son affectation est portee par le locataire, et la requete
 * de permissions ramene les droits du locataire pour <em>toute</em> ressource.</p>
 *
 * <p>Mesure du 2026-09-26, compte {@code agent-mcp} du locataire {@code energie-demo} :
 * {@code POST /jobs/{id}/runs} rendait {@code 400 UNAUTHORIZED}. C'est le blocage des actes 4 et 7
 * de la demonstration, attribue jusque-la au catalogue de roles
 * ({@code docs/handoff/J3-15.md} §1ter : « seul un Tenant Administrator peut lancer »).</p>
 */
class RunPermissionSemanticsTest {

    private static final Tenant TENANT = tenant();
    private static final Scope PROJET = Scope.of("project", "30070f44", "/run/create");
    private static final Scope JOB = Scope.of("job", "76a8339c", "/run/create");

    private static Tenant tenant() {
        Tenant t = new Tenant();
        t.setId("energie-demo");
        return t;
    }

    /** Un service qui n'accorde que les portees citees : le decor exact d'un {@code Job Owner}. */
    private static AbstractRbacService accordant(Scope... accordees) {
        Set<String> cles = Set.of(java.util.Arrays.stream(accordees)
                .map(s -> s.getType() + "/" + s.getId() + "/" + s.getPermission())
                .toArray(String[]::new));
        return new AbstractRbacService() {
            @Override
            public Mono<Boolean> hasPermission(Tenant tenant, Scope scope) {
                return Mono.just(cles.contains(scope.getType() + "/" + scope.getId() + "/" + scope.getPermission()));
            }

            @Override
            public Mono<Boolean> hasPermission(Tenant tenant, Scope scope, String principalType, String principalId) {
                return hasPermission(tenant, scope);
            }

            @Override
            public Mono<Void> assign(Tenant tenant, String roleId, String principalType, String principalId,
                                     String resourceType, String resourceId) {
                return Mono.empty();
            }
        };
    }

    @Test
    @DisplayName("un Job Owner (droit sur le JOB seulement) peut lancer : c'est ANY")
    void aJobOwnerCanRun() {
        StepVerifier.create(accordant(JOB).doIfAnyPermissions(TENANT, List.of(PROJET, JOB), Mono.just("run")))
                .expectNext("run")
                .verifyComplete();
    }

    @Test
    @DisplayName("un Project Owner (droit sur le PROJET seulement) peut lancer : c'est ANY")
    void aProjectOwnerCanRun() {
        StepVerifier.create(accordant(PROJET).doIfAnyPermissions(TENANT, List.of(PROJET, JOB), Mono.just("run")))
                .expectNext("run")
                .verifyComplete();
    }

    @Test
    @DisplayName("ALL refuse les deux — c'est le defaut qui bloquait les actes 4 et 7")
    void allRefusesBoth() {
        for (Scope accordee : List.of(PROJET, JOB)) {
            StepVerifier.create(accordant(accordee).doIfAllPermissions(TENANT, List.of(PROJET, JOB), Mono.just("run")))
                    .verifyErrorSatisfies(e -> assertThat(e).isInstanceOf(InternalException.class));
        }
    }

    @Test
    @DisplayName("sans aucun droit, le refus NOMME les deux portees, separees")
    void theRefusalNamesBothScopes() {
        StepVerifier.create(accordant().doIfAnyPermissions(TENANT, List.of(PROJET, JOB), Mono.just("run")))
                .verifyErrorSatisfies(e -> assertThat(e.getMessage())
                        // Sans separateur, les deux droits sortaient colles : « …on project
                        // 30070f44/run/create on job 76a8339c », qu'on lisait comme UN droit sur
                        // une ressource au nom absurde.
                        .contains("/run/create on project 30070f44, /run/create on job 76a8339c"));
    }

    @Test
    @DisplayName("describe() liste les portees separement")
    void describeSeparates() {
        assertThat(AbstractRbacService.describe(List.of(PROJET, JOB)))
                .isEqualTo("/run/create on project 30070f44, /run/create on job 76a8339c");
        assertThat(AbstractRbacService.describe(List.of(JOB))).isEqualTo("/run/create on job 76a8339c");
    }
}
