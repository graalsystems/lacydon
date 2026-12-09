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
import graal.systems.core.InternalException;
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
import org.springframework.security.oauth2.jwt.Jwt;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuples;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ExperimentManager#createExperiment} par un jeton MACHINE. Prod, 2026-10-30 (trace
 * c5b8cc0f0564cafd6a25e3996f1b7021, client {@code graal-seed}) : « The mapper [ExperimentManager$$Lambda]
 * returned a null value », 500 — le propriétaire était lu par {@code getUser()}, nul pour un jeton CLIENT.
 */
class ExperimentManagerCreateTest {

    private final Tenant tenant = new Tenant();
    private final Project project = new Project();
    private final ExperimentRepositoryAdapter experiments = Mockito.mock(ExperimentRepositoryAdapter.class);
    private final ActivityRepositoryAdapter activities = Mockito.mock(ActivityRepositoryAdapter.class);
    private final RbacService rbac = Mockito.mock(RbacService.class);
    private ExperimentManager manager;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.tenant.setId("graal-admin");
        this.project.setId("prj-1");
        Mockito.when(this.rbac.doIfAnyPermissions(ArgumentMatchers.any(), ArgumentMatchers.anyList(), ArgumentMatchers.<Mono<Object>>any()))
                .thenAnswer(inv -> inv.getArgument(2));
        Mockito.when(this.rbac.assignForCurrentUser(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(Mono.empty());
        SearchOperationAdapter search = Mockito.mock(SearchOperationAdapter.class);
        Mockito.when(search.save(ArgumentMatchers.any(Tenant.class), ArgumentMatchers.any())).thenReturn(Mono.empty());
        QuotaManagerInputPort quotas = Mockito.mock(QuotaManagerInputPort.class);
        Mockito.when(quotas.canUpdateQuota(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(Mono.just(Tuples.of(true, 0, 0, 100)));
        Mockito.when(this.experiments.createExperiment(ArgumentMatchers.eq(this.tenant), ArgumentMatchers.eq(this.project), ArgumentMatchers.any()))
                .thenAnswer(inv -> Mono.just(inv.getArgument(2)));
        InstantFactory instants = Mockito.mock(InstantFactory.class);
        Mockito.when(instants.now()).thenReturn(Instant.parse("2026-10-30T10:00:00Z"));
        this.manager = new ExperimentManager(this.experiments, instants, search, quotas, this.activities, this.rbac);
    }

    private Mono<Experiment> createAs(InternalAuthentication authentication) {
        Experiment experiment = new Experiment();
        experiment.setName("previsions");
        return this.manager.createExperiment(this.tenant, this.project, experiment)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication));
    }

    private static Jwt clientJwt(String azp) {
        return Jwt.withTokenValue("t").header("alg", "none").subject("service-account-" + azp).claim("azp", azp).build();
    }

    @Test
    @DisplayName("un jeton CLIENT crée l'expérience ; son propriétaire est le client (azp), il en devient Experiment Owner")
    void aClientTokenCreates() {
        InternalAuthentication client = new InternalAuthentication("graal-admin", AuthenticationType.CLIENT, null, clientJwt("graal-seed"), List.of(), false, null);

        Experiment created = createAs(client).block();

        assertThat(created).isNotNull();
        assertThat(created.getOwner()).isEqualTo("graal-seed");
        Mockito.verify(this.rbac).assignForCurrentUser(ArgumentMatchers.eq(this.tenant), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.eq(created.getId()));
        // Le fil d'activité est celui des utilisateurs : rien pour un client.
        Mockito.verifyNoInteractions(this.activities);
    }

    @Test
    @DisplayName("un utilisateur reste le propriétaire de ce qu'il crée")
    void aUserStillOwns() {
        User alice = new User();
        alice.setId("usr-alice");
        Mockito.when(this.activities.createExperiment(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(Mono.empty());
        InternalAuthentication user = new InternalAuthentication("graal-admin", AuthenticationType.USER, alice, null, List.of(), false, null);

        assertThat(createAs(user).block().getOwner()).isEqualTo("usr-alice");
    }

    @Test
    @DisplayName("un jeton sans principal identifiable : refus nommé UNAUTHORIZED, jamais un NullPointerException")
    void noIdentifiablePrincipalIsRefused() {
        InternalAuthentication anonymous = new InternalAuthentication("graal-admin", AuthenticationType.CLIENT, null, null, List.of(), false, null);

        assertThatThrownBy(() -> createAs(anonymous).block())
                .isInstanceOfSatisfying(InternalException.class, e -> assertThat(e.getError().getCode()).isEqualTo("UNAUTHORIZED"));
        Mockito.verifyNoInteractions(this.experiments);
    }
}
