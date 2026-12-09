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
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.Graph;
import graal.systems.system.adapter.GraphRepositoryAdapter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Même défaut que la création d'une expérience (prod, 2026-10-30) : {@code createGraph} lisait le propriétaire par
 * {@code getUser()}, nul pour un jeton CLIENT → « The mapper returned a null value », 500. Le client (azp) est
 * désormais le propriétaire, et il modifie son graphe sans {@code /tenant/admin}.
 */
class GraphManagerClientOwnerTest {

    private final Tenant tenant = new Tenant();
    private final GraphRepositoryAdapter graphs = Mockito.mock(GraphRepositoryAdapter.class);
    private final RbacService rbac = Mockito.mock(RbacService.class);
    private final InternalAuthentication client = new InternalAuthentication("graal-admin", AuthenticationType.CLIENT, null,
            Jwt.withTokenValue("t").header("alg", "none").subject("service-account-graal-seed").claim("azp", "graal-seed").build(),
            List.of(), false, null);
    private final GraphManager manager;

    GraphManagerClientOwnerTest() {
        this.tenant.setId("graal-admin");
        InstantFactory instants = Mockito.mock(InstantFactory.class);
        Mockito.when(instants.now()).thenReturn(Instant.parse("2026-10-30T10:00:00Z"));
        Mockito.when(this.graphs.createGraph(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(inv -> Mono.just(inv.getArgument(1)));
        Mockito.when(this.graphs.updateGraph(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(inv -> Mono.just(inv.getArgument(1)));
        this.manager = new GraphManager(this.graphs, instants, this.rbac);
    }

    @Test
    @DisplayName("un jeton CLIENT crée un graphe dont il est propriétaire, et le modifie sans /tenant/admin")
    void aClientOwnsWhatItCreates() {
        Graph graph = new Graph();
        graph.setName("dag");
        Graph created = this.manager.createGraph(this.tenant, graph)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(this.client)).block();
        assertThat(created).isNotNull();
        assertThat(created.getOwner()).isEqualTo("graal-seed");

        Graph renamed = new Graph();
        renamed.setId(created.getId());
        renamed.setName("dag-2");
        assertThat(this.manager.updateGraph(this.tenant, created, renamed)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(this.client)).block()).isNotNull();
        Mockito.verifyNoInteractions(this.rbac);
    }
}
