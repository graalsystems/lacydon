// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.Endpoint;
import graal.systems.system.Project;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.ActivityRepositoryAdapter;
import graal.systems.system.adapter.EndpointRepositoryAdapter;
import graal.systems.system.adapter.EndpointSchedulerAdapter;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.adapter.UsageRepositoryAdapter;
import graal.systems.system.port.LoggingManagerInputPort;
import graal.systems.system.port.ModelManagerInputPort;
import graal.systems.system.port.QuotaManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The number of replicas of an endpoint: the cluster is asked first, the row follows when it agreed. */
class EndpointManagerScaleTest {

    private final Tenant tenant = new Tenant();
    private final Project project = new Project();
    private EndpointRepositoryAdapter endpoints;
    private EndpointSchedulerAdapter scheduler;
    private EndpointManager manager;

    @BeforeEach
    void setUp() {
        this.tenant.setId("t-a");
        this.project.setId("p1");
        this.endpoints = Mockito.mock(EndpointRepositoryAdapter.class);
        this.scheduler = Mockito.mock(EndpointSchedulerAdapter.class);
        SearchOperationAdapter search = Mockito.mock(SearchOperationAdapter.class);
        Mockito.when(search.update(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        RbacService rbac = Mockito.mock(RbacService.class);
        Mockito.when(rbac.doIfAnyPermissions(ArgumentMatchers.any(), ArgumentMatchers.anyList(), ArgumentMatchers.<Mono<Object>>any()))
                .thenAnswer(inv -> inv.getArgument(2));
        Mockito.when(this.endpoints.updateEndpoint(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenAnswer(inv -> Mono.just(inv.getArgument(2)));
        this.manager = new EndpointManager(this.endpoints, new DefaultInstantFactory(), search, Mockito.mock(QuotaManagerInputPort.class),
                this.scheduler, rbac, Mockito.mock(UsageRepositoryAdapter.class), Mockito.mock(ActivityRepositoryAdapter.class),
                Mockito.mock(ModelManagerInputPort.class), Mockito.mock(LoggingManagerInputPort.class));
    }

    private static Endpoint endpoint(String name, int replicas) {
        Endpoint endpoint = new Endpoint();
        endpoint.setId("e1");
        endpoint.setName(name);
        endpoint.setModelId("p1.forecast");
        endpoint.setReplicas(replicas);
        return endpoint;
    }

    private Mono<Endpoint> patch(Endpoint before, Endpoint after) {
        return this.manager.updateEndpoint(this.tenant, this.project, before, after);
    }

    private void clusterAnswers(Mono<Void> answer) {
        Mockito.when(this.scheduler.update(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(answer);
    }

    @Test
    @DisplayName("refused by the cluster: the row keeps what runs, and the same request asks the cluster again")
    void refusedByTheCluster() {
        clusterAnswers(Mono.error(StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.wrapAsException("infra")));
        for (int attempt = 1; attempt <= 2; attempt++) {
            assertThatThrownBy(() -> patch(endpoint("forecast", 3), endpoint("forecast", 1)).block()).isInstanceOf(InternalException.class);
            Mockito.verify(this.scheduler, Mockito.times(attempt)).update(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
        }
        Mockito.verify(this.endpoints, Mockito.never()).updateEndpoint(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("accepted by the cluster: the row says the new number")
    void acceptedByTheCluster() {
        clusterAnswers(Mono.empty());
        assertThat(patch(endpoint("forecast", 3), endpoint("forecast", 1)).block()).extracting(Endpoint::getReplicas).isEqualTo(1);
        Mockito.verify(this.scheduler).update(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.argThat(e -> e.getReplicas() == 1));
        Mockito.verify(this.endpoints).updateEndpoint(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.argThat(e -> e.getReplicas() == 1));
    }

    @Test
    @DisplayName("a name the row cannot hold: refused before the cluster is asked, or it would run another number than the row says")
    void aNameTheRowCannotHold() {
        clusterAnswers(Mono.empty());
        assertThatThrownBy(() -> patch(endpoint("forecast", 3), endpoint(null, 0)).block()).isInstanceOf(InternalException.class);
        Mockito.verifyNoInteractions(this.scheduler);
        Mockito.verify(this.endpoints, Mockito.never()).updateEndpoint(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("a new name asks nothing of the cluster")
    void aNewName() {
        assertThat(patch(endpoint("forecast", 3), endpoint("sales", 3)).block()).extracting(Endpoint::getName).isEqualTo("sales");
        Mockito.verifyNoInteractions(this.scheduler);
    }
}
