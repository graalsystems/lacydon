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
 * The difference between {@code doIfAnyPermissions} and {@code doIfAllPermissions}, and why
 * launching a job needs the former.
 *
 * <h2>The measured defect</h2>
 * <p>{@code JobManager.createRunForJob} and {@code WorkflowManager.createRunForWorkflow}
 * used {@code doIfAllPermissions}: {@code /run/create} on the PROJECT
 * <strong>and</strong> on the JOB. <strong>No role of the seeded catalog satisfies both</strong>:
 * {@code Project Owner} carries {@code /run/*} on their project and nothing on a job they did not create,
 * {@code Job Owner} carries {@code /run/*} on THEIR job and nothing on the project. Only a
 * {@code Tenant Administrator} passed — their assignment is carried by the tenant, and the permission
 * query brings back the tenant's permissions for <em>any</em> resource.</p>
 *
 * <p>Measured on 2026-09-26, {@code agent-mcp} account of tenant {@code energie-demo}:
 * {@code POST /jobs/{id}/runs} returned {@code 400 UNAUTHORIZED}. This is what blocked acts 4 and 7
 * of the demonstration, until then attributed to the role catalog
 * ({@code docs/handoff/J3-15.md} §1ter: "only a Tenant Administrator can launch").</p>
 */
class RunPermissionSemanticsTest {

    private static final Tenant TENANT = tenant();
    private static final Scope PROJECT = Scope.of("project", "30070f44", "/run/create");
    private static final Scope JOB = Scope.of("job", "76a8339c", "/run/create");

    private static Tenant tenant() {
        Tenant t = new Tenant();
        t.setId("energie-demo");
        return t;
    }

    /** A service that only grants the scopes listed: the exact setting of a {@code Job Owner}. */
    private static AbstractRbacService granting(Scope... accordees) {
        Set<String> keys = Set.of(java.util.Arrays.stream(accordees)
                .map(s -> s.getType() + "/" + s.getId() + "/" + s.getPermission())
                .toArray(String[]::new));
        return new AbstractRbacService() {
            @Override
            public Mono<Boolean> hasPermission(Tenant tenant, Scope scope) {
                return Mono.just(keys.contains(scope.getType() + "/" + scope.getId() + "/" + scope.getPermission()));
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
    @DisplayName("a Job Owner (permission on the JOB only) can launch: it is ANY")
    void aJobOwnerCanRun() {
        StepVerifier.create(granting(JOB).doIfAnyPermissions(TENANT, List.of(PROJECT, JOB), Mono.just("run")))
                .expectNext("run")
                .verifyComplete();
    }

    @Test
    @DisplayName("a Project Owner (permission on the PROJECT only) can launch: it is ANY")
    void aProjectOwnerCanRun() {
        StepVerifier.create(granting(PROJECT).doIfAnyPermissions(TENANT, List.of(PROJECT, JOB), Mono.just("run")))
                .expectNext("run")
                .verifyComplete();
    }

    @Test
    @DisplayName("ALL refuses both — that is the default that blocked acts 4 and 7")
    void allRefusesBoth() {
        for (Scope granted : List.of(PROJECT, JOB)) {
            StepVerifier.create(granting(granted).doIfAllPermissions(TENANT, List.of(PROJECT, JOB), Mono.just("run")))
                    .verifyErrorSatisfies(e -> assertThat(e).isInstanceOf(InternalException.class));
        }
    }

    @Test
    @DisplayName("without any permission, the refusal NAMES both scopes, separately")
    void theRefusalNamesBothScopes() {
        StepVerifier.create(granting().doIfAnyPermissions(TENANT, List.of(PROJECT, JOB), Mono.just("run")))
                .verifyErrorSatisfies(e -> assertThat(e.getMessage())
                        // Without a separator, the two permissions came out glued: "…on project
                        // 30070f44/run/create on job 76a8339c", which read as ONE permission on
                        // a resource with an absurd name.
                        .contains("/run/create on project 30070f44, /run/create on job 76a8339c"));
    }

    @Test
    @DisplayName("describe() lists the scopes separately")
    void describeSeparates() {
        assertThat(AbstractRbacService.describe(List.of(PROJECT, JOB)))
                .isEqualTo("/run/create on project 30070f44, /run/create on job 76a8339c");
        assertThat(AbstractRbacService.describe(List.of(JOB))).isEqualTo("/run/create on job 76a8339c");
    }
}
