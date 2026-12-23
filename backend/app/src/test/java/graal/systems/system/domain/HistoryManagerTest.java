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
import graal.systems.core.InternalAuthentication;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.Infrastructure;
import graal.systems.system.Job;
import graal.systems.system.ResourceHistory;
import graal.systems.system.Result;
import graal.systems.system.adapter.EndpointRepositoryAdapter;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.MetaRepositoryAdapter;
import graal.systems.system.adapter.ProjectRepositoryAdapter;
import graal.systems.system.adapter.ResourceHistoryRepositoryAdapter;
import graal.systems.system.adapter.SearchHistoryRepositoryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

/**
 * Audit of 2026-10-25: {@code GET /history} returned the entity read from the repository, with no permission or
 * view, for any id set by {@code POST /history}. It now follows the global search rule (ADR 0043).
 */
class HistoryManagerTest {

    private final Tenant tenant = new Tenant();
    private final ResourceHistoryRepositoryAdapter history = Mockito.mock(ResourceHistoryRepositoryAdapter.class);
    private final InfrastructureRepositoryAdapter infrastructures = Mockito.mock(InfrastructureRepositoryAdapter.class);
    private final JobRepositoryAdapter jobs = Mockito.mock(JobRepositoryAdapter.class);
    private final RbacService rbac = Mockito.mock(RbacService.class);
    private final HistoryManager manager = new HistoryManager(Mockito.mock(SearchHistoryRepositoryAdapter.class), this.history,
            new ResultManager(Mockito.mock(ProjectRepositoryAdapter.class), this.jobs, this.infrastructures,
                    Mockito.mock(WorkflowRepositoryAdapter.class), Mockito.mock(EndpointRepositoryAdapter.class), Mockito.mock(MetaRepositoryAdapter.class)),
            Mockito.mock(InstantFactory.class), this.rbac);

    private static ResourceHistory entry(String type, String id) {
        ResourceHistory entry = new ResourceHistory();
        entry.setResourceType(type);
        entry.setResourceId(id);
        return entry;
    }

    @Test
    @DisplayName("readable: a summary without the target; refused, or of an unfiltered type (secret, identity…): removed")
    void historyIsFilteredAndSummarized() {
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId("infra-1");
        infrastructure.setName("dev");
        KubernetesTarget target = new KubernetesTarget();
        target.setKubeconfig("kubeconfig-sealed");
        infrastructure.setTarget(target);
        Job job = new Job();
        job.setId("job-1");
        job.setName("job of another project");
        job.setProjectId("p-other");
        Mockito.when(this.history.findHistoryForUser(any(), any())).thenReturn(Flux.just(
                entry("infrastructure", "infra-1"), entry("job", "job-1"), entry("secret", "s-1"), entry("identity", "i-1")));
        Mockito.when(this.infrastructures.findInfrastructureById(any(), eq("infra-1"))).thenReturn(Mono.just(infrastructure));
        Mockito.when(this.jobs.findJobByJobId(any(), eq("job-1"))).thenReturn(Mono.just(job));
        Mockito.when(this.rbac.hasAnyPermissions(any(), eq(List.of(Scope.of(CommonActions.INFRASTRUCTURE, "infra-1", CommonActions.INFRASTRUCTURE_READ)))))
                .thenReturn(Mono.just(true));
        Mockito.when(this.rbac.hasAnyPermissions(any(), eq(List.of(Scope.of(CommonActions.PROJECT, "p-other", CommonActions.PROJECT_READ),
                Scope.of(CommonActions.JOB, "job-1", CommonActions.JOB_READ))))).thenReturn(Mono.just(false));

        User user = new User();
        user.setId("claire");
        InternalAuthentication auth = new InternalAuthentication("energie-demo", AuthenticationType.USER, user, "claire", List.of(), false, null);
        List<Result> results = this.manager.findResourceHistoryForUser(this.tenant)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))
                .collectList().block();

        assertThat(results).hasSize(1);
        assertThat(results.getFirst().getType()).isEqualTo("infrastructure");
        assertThat(results.getFirst().getResult()).isEqualTo(Map.of("id", "infra-1", "name", "dev"));
    }

    @Test
    @DisplayName("a CLIENT token has no history: empty, nothing written, no more 500 'mapper returned a null value'")
    void aClientHasNoHistory() {
        InternalAuthentication client = new InternalAuthentication("energie-demo", AuthenticationType.CLIENT, null, "graal-seed", List.of(), false, null);

        assertThat(this.manager.findResourceHistoryForUser(this.tenant)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(client)).collectList().block()).isEmpty();
        this.manager.addResourceHistoryForUser(this.tenant, entry("job", "job-1"))
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(client)).block();
        Mockito.verify(this.history, Mockito.never()).addHistoryForUser(any(), any(), any());
    }

    @Test
    @DisplayName("POST /history: a type that the history does not return (secret, identity…) is refused, nothing is written")
    void unknownTypesAreRefused() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.manager.addResourceHistoryForUser(this.tenant, entry("secret", "s-1")).block())
                .isInstanceOfSatisfying(graal.systems.core.InternalException.class, e -> assertThat(e.getError().getCode()).isEqualTo("WRONG_TYPE_PARAMETER"));
        Mockito.verify(this.history, Mockito.never()).addHistoryForUser(any(), any(), any());
    }
}
