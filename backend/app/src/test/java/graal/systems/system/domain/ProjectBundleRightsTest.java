// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.Tenant;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.Project;
import graal.systems.system.adapter.DataConnectionRepositoryAdapter;
import graal.systems.system.adapter.IdentityRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.ProjectInventoryAdapter;
import graal.systems.system.adapter.TriggerRepositoryAdapter;
import graal.systems.system.adapter.UserRepositoryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.port.ApplyManagerInputPort;
import graal.systems.system.port.LibraryManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;

/**
 * The port asks for the right itself: a caller that is not the route (an add-on module) reads nothing without it.
 * The route also finds the project with its right, so only a test at the port sees this one.
 */
class ProjectBundleRightsTest {

    /** A collaborator that fails whatever is read from it. */
    private static <T> T unreadable(Class<T> type) {
        return Mockito.mock(type, call -> {
            AssertionError read = new AssertionError("read without the right: " + call.getMethod().getName());
            Class<?> returned = call.getMethod().getReturnType();
            return returned == Flux.class ? Flux.error(read) : returned == Mono.class ? Mono.error(read) : null;
        });
    }

    @Test
    @DisplayName("without the right on the project, the export reads nothing")
    @SuppressWarnings("unchecked")
    void exportAsksFirst() {
        RbacService rbac = Mockito.mock(RbacService.class);
        Mockito.when(rbac.doIfPermission(any(), any(), any(Mono.class))).thenReturn(Mono.error(new IllegalStateException("refused")));
        ProjectBundleManager manager = new ProjectBundleManager(rbac, unreadable(ProjectInventoryAdapter.class),
                unreadable(JobRepositoryAdapter.class), unreadable(WorkflowRepositoryAdapter.class),
                unreadable(DataConnectionRepositoryAdapter.class), unreadable(TriggerRepositoryAdapter.class),
                unreadable(IdentityRepositoryAdapter.class), unreadable(UserRepositoryAdapter.class),
                Mockito.mock(ObjectProvider.class), unreadable(LibraryManagerInputPort.class), unreadable(ApplyManagerInputPort.class),
                new ObjectMapper());
        Tenant tenant = new Tenant();
        tenant.setId("t");
        Project project = new Project();
        project.setId("p");
        assertThatThrownBy(() -> manager.export(tenant, project).block()).hasMessage("refused");
    }
}
