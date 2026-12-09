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
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.Experiment;
import graal.systems.system.Project;
import graal.systems.system.adapter.ActivityRepositoryAdapter;
import graal.systems.system.adapter.ExperimentRepositoryAdapter;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.port.QuotaManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;

/**
 * {@link ExperimentManager#deleteExperimentById} : {@code deleteExperiment} rend un {@code Mono<Void>}. Avec
 * {@code .flatMap(r -> …)}, l'entrée « expérience supprimée » du fil d'activité n'était JAMAIS écrite
 * (balayage typé du 2026-10-25) ; avec {@code .then(…)}, elle l'est, et son échec ne fait pas échouer la
 * suppression.
 */
class ExperimentManagerDeleteTest {

    private final Tenant tenant = new Tenant();
    private final Project project = new Project();
    private final Experiment experiment = new Experiment();
    private final User alice = new User();
    private final ExperimentRepositoryAdapter experiments = Mockito.mock(ExperimentRepositoryAdapter.class);
    private final ActivityRepositoryAdapter activities = Mockito.mock(ActivityRepositoryAdapter.class);
    private ExperimentManager manager;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.tenant.setId("energie-demo");
        this.project.setId("prj-1");
        this.experiment.setId("exp-1");
        this.alice.setId("usr-alice");
        RbacService rbac = Mockito.mock(RbacService.class);
        Mockito.when(rbac.doIfAnyPermissions(ArgumentMatchers.any(), ArgumentMatchers.anyList(), ArgumentMatchers.<Mono<Object>>any()))
                .thenAnswer(inv -> inv.getArgument(2));
        Mockito.when(rbac.forgetResource(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.just(0L));
        SearchOperationAdapter search = Mockito.mock(SearchOperationAdapter.class);
        Mockito.when(search.delete(ArgumentMatchers.any(Tenant.class), ArgumentMatchers.any())).thenReturn(Mono.empty());
        QuotaManagerInputPort quotas = Mockito.mock(QuotaManagerInputPort.class);
        Mockito.when(quotas.incrementOrDecrementValueForQuota(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.just(0));
        Mockito.when(this.experiments.findExperimentById(this.tenant, this.project, "exp-1")).thenReturn(Mono.just(this.experiment));
        Mockito.when(this.experiments.deleteExperiment(this.tenant, this.project, this.experiment)).thenReturn(Mono.empty());
        this.manager = new ExperimentManager(this.experiments, Mockito.mock(InstantFactory.class), search, quotas, this.activities, rbac);
    }

    private Mono<Experiment> deleteAsAlice() {
        InternalAuthentication authentication = new InternalAuthentication("energie-demo", AuthenticationType.USER, this.alice, null, List.of(), false, null);
        return this.manager.deleteExperimentById(this.tenant, this.project, "exp-1")
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication));
    }

    @Test
    @DisplayName("supprimer une expérience l'inscrit au fil d'activité du projet, et rend l'expérience")
    void deletionIsRecordedInTheActivityFeed() {
        Mockito.when(this.activities.deleteExperiment(this.tenant, this.alice, this.project, this.experiment)).thenReturn(Mono.empty());

        StepVerifier.create(deleteAsAlice()).expectNext(this.experiment).verifyComplete();
        Mockito.verify(this.experiments).deleteExperiment(this.tenant, this.project, this.experiment);
        Mockito.verify(this.activities).deleteExperiment(this.tenant, this.alice, this.project, this.experiment);
    }

    @Test
    @DisplayName("un fil d'activité en panne ne fait pas échouer la suppression")
    void aFailingActivityFeedDoesNotFailTheDeletion() {
        Mockito.when(this.activities.deleteExperiment(this.tenant, this.alice, this.project, this.experiment))
                .thenReturn(Mono.error(new IllegalStateException("timeline indisponible")));

        StepVerifier.create(deleteAsAlice()).expectNext(this.experiment).verifyComplete();
    }
}
