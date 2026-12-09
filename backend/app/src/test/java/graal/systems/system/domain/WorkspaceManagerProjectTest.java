// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.SharedErrorCodes;
import graal.systems.core.Tenant;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.Project;
import graal.systems.system.Workspace;
import graal.systems.system.adapter.ProjectRepositoryAdapter;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.adapter.UsageRepositoryAdapter;
import graal.systems.system.adapter.WorkspaceRepositoryAdapter;
import graal.systems.system.adapter.WorkspaceSchedulerAdapter;
import graal.systems.system.port.QuotaManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Dettes 41 et 58 (2026-10-06) : un espace rattaché à un projet s'ouvre, se modifie, se démarre et
 * s'arrête par qui modifie le projet ; le rattachement exige un projet DU locataire, modifiable par
 * l'appelant. Ordonnanceur Kubernetes simulé ; RBAC simulé par un ensemble de droits accordés.
 */
class WorkspaceManagerProjectTest {

    private final Tenant tenant = new Tenant();
    private final Set<String> granted = new HashSet<>();
    private WorkspaceRepositoryAdapter workspaces;
    private WorkspaceSchedulerAdapter scheduler;
    private ProjectRepositoryAdapter projects;
    private WorkspaceManager manager;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.tenant.setId("t-a");
        this.workspaces = Mockito.mock(WorkspaceRepositoryAdapter.class);
        this.scheduler = Mockito.mock(WorkspaceSchedulerAdapter.class);
        this.projects = Mockito.mock(ProjectRepositoryAdapter.class);
        SearchOperationAdapter search = Mockito.mock(SearchOperationAdapter.class);
        Mockito.when(search.update(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        RbacService rbac = Mockito.mock(RbacService.class);
        Mockito.when(rbac.doIfAnyPermissions(ArgumentMatchers.any(), ArgumentMatchers.anyList(), ArgumentMatchers.<Mono<Object>>any()))
                .thenAnswer(inv -> allowed(inv.getArgument(1)) ? inv.getArgument(2) : refused());
        Mockito.when(rbac.doIfPermission(ArgumentMatchers.any(), ArgumentMatchers.anyString(), ArgumentMatchers.anyString(), ArgumentMatchers.anyString(), ArgumentMatchers.<Mono<Object>>any()))
                .thenAnswer(inv -> this.granted.contains(inv.getArgument(1) + ":" + inv.getArgument(2) + ":" + inv.getArgument(3)) ? inv.getArgument(4) : refused());
        Mockito.when(this.scheduler.start(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        Mockito.when(this.scheduler.stop(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        Mockito.when(this.workspaces.touchWorkspace(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        Mockito.when(this.workspaces.updateWorkspace(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(inv -> Mono.just(inv.getArgument(1)));
        Mockito.when(this.workspaces.markWorkspaceStopped(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.anyBoolean())).thenReturn(Mono.empty());
        Mockito.when(this.workspaces.markWorkspaceStarted(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        Mockito.when(this.workspaces.findRunningSince(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        this.manager = new WorkspaceManager(this.workspaces, new DefaultInstantFactory(), search, Mockito.mock(QuotaManagerInputPort.class),
                this.scheduler, rbac, Mockito.mock(UsageRepositoryAdapter.class), this.projects);
    }

    private boolean allowed(List<Scope> scopes) {
        return scopes.stream().anyMatch(s -> this.granted.contains(s.getType() + ":" + s.getId() + ":" + s.getPermission()));
    }

    private static <T> Mono<T> refused() {
        return Mono.error(SharedErrorCodes.UNAUTHORIZED.wrapAsException("refusé"));
    }

    private Workspace workspace(String id, String projectId) {
        Workspace workspace = new Workspace();
        workspace.setId(id);
        workspace.setType("vscode");
        workspace.setProjectId(projectId);
        Mockito.when(this.workspaces.findWorkspaceById(this.tenant, id)).thenReturn(Mono.just(workspace));
        return workspace;
    }

    private void project(String id) {
        Project project = new Project();
        project.setId(id);
        Mockito.when(this.projects.findProjectById(this.tenant, id)).thenReturn(Mono.just(project));
    }

    @Test
    @DisplayName("qui modifie le projet démarre, arrête et ouvre l'espace qui y est rattaché")
    void aProjectEditorDrivesTheAttachedWorkspace() {
        Workspace workspace = workspace("ws-1", "p-1");
        this.granted.add(CommonActions.PROJECT + ":p-1:" + CommonActions.PROJECT_EDIT);

        assertThat(this.manager.startWorkspace(this.tenant, "ws-1").block()).isSameAs(workspace);
        assertThat(this.manager.stopWorkspace(this.tenant, "ws-1").block()).isSameAs(workspace);
        assertThat(this.manager.openWorkspace(this.tenant, "ws-1").block()).isSameAs(workspace);
        Mockito.verify(this.scheduler).start(this.tenant, workspace);
        Mockito.verify(this.scheduler).stop(this.tenant, workspace);
        // SEC-12 : l'état voulu suit, pour la somme des ressources du locataire.
        // F8.12 : la reprise d'un espace arrêté pose le début de sa période de marche.
        Mockito.verify(this.workspaces).markWorkspaceStarted(ArgumentMatchers.eq(this.tenant), ArgumentMatchers.eq("ws-1"), ArgumentMatchers.any());
        Mockito.verify(this.workspaces).markWorkspaceStopped(this.tenant, "ws-1", true);
    }

    @Test
    @DisplayName("le droit d'un projet ne vaut rien sur un espace qui n'y est PAS rattaché ; la lecture du projet n'ouvre pas")
    void aProjectRightDoesNotReachAnotherWorkspace() {
        workspace("ws-libre", null);
        workspace("ws-1", "p-1");
        this.granted.add(CommonActions.PROJECT + ":p-1:" + CommonActions.PROJECT_EDIT);
        this.granted.add(CommonActions.PROJECT + ":p-1:" + CommonActions.PROJECT_READ);

        assertThatThrownBy(() -> this.manager.startWorkspace(this.tenant, "ws-libre").block()).hasMessageContaining("UNAUTHORIZED");
        this.granted.remove(CommonActions.PROJECT + ":p-1:" + CommonActions.PROJECT_EDIT);
        assertThatThrownBy(() -> this.manager.openWorkspace(this.tenant, "ws-1").block()).as("lecteur du projet").hasMessageContaining("UNAUTHORIZED");
        assertThatThrownBy(() -> this.manager.stopWorkspace(this.tenant, "ws-1").block()).hasMessageContaining("UNAUTHORIZED");
        Mockito.verifyNoInteractions(this.scheduler);
    }

    @Test
    @DisplayName("un espace sans type est refusé en MISSING_PARAMETER, pas en NullPointerException (500)")
    void aWorkspaceWithoutTypeIsAMissingParameter() {
        Workspace workspace = new Workspace();
        workspace.setName("sans-type");

        assertThatThrownBy(() -> this.manager.createWorkspace(this.tenant, workspace).block()).hasMessageContaining("MISSING_PARAMETER");
        workspace.setType("  ");
        assertThatThrownBy(() -> this.manager.createWorkspace(this.tenant, workspace).block()).hasMessageContaining("MISSING_PARAMETER");
        Mockito.verify(this.workspaces, Mockito.never()).createWorkspace(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("/workspace/edit sur l'espace suffit toujours ; sans aucun droit, refus — que l'espace existe ou non")
    void theWorkspaceRightStillWorksAndAStrangerIsRefused() {
        Workspace workspace = workspace("ws-1", "p-1");
        Mockito.when(this.workspaces.findWorkspaceById(this.tenant, "inconnu")).thenReturn(Mono.empty());

        assertThatThrownBy(() -> this.manager.stopWorkspace(this.tenant, "ws-1").block()).hasMessageContaining("UNAUTHORIZED");
        assertThatThrownBy(() -> this.manager.stopWorkspace(this.tenant, "inconnu").block()).as("même refus, pas de 404 révélateur").hasMessageContaining("UNAUTHORIZED");

        this.granted.add(CommonActions.WORKSPACE + ":ws-1:" + CommonActions.WORKSPACE_EDIT);
        this.granted.add(CommonActions.WORKSPACE + ":inconnu:" + CommonActions.WORKSPACE_EDIT);
        assertThat(this.manager.stopWorkspace(this.tenant, "ws-1").block()).isSameAs(workspace);
        assertThat(this.manager.stopWorkspace(this.tenant, "inconnu").blockOptional()).as("avec le droit : vide, donc 404").isEmpty();
    }

    @Test
    @DisplayName("rattacher à un projet d'un AUTRE locataire (absent de celui-ci) : PROJECT_NOT_FOUND, rien d'écrit")
    void attachingToAForeignProjectIsRefused() {
        Workspace old = workspace("ws-1", null);
        this.granted.add(CommonActions.WORKSPACE + ":ws-1:" + CommonActions.WORKSPACE_EDIT);
        Mockito.when(this.projects.findProjectById(this.tenant, "p-de-b")).thenReturn(Mono.empty());
        Workspace patched = copy(old, "p-de-b");

        assertThatThrownBy(() -> this.manager.updateWorkspace(this.tenant, old, patched).block()).hasMessageContaining("PROJECT_NOT_FOUND");
        Mockito.verify(this.workspaces, Mockito.never()).updateWorkspace(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("rattacher exige /project/edit sur le NOUVEAU projet ; avec lui, le rattachement s'écrit")
    void attachingRequiresTheProjectEditRight() {
        Workspace old = workspace("ws-1", null);
        project("p-1");
        this.granted.add(CommonActions.WORKSPACE + ":ws-1:" + CommonActions.WORKSPACE_EDIT);

        assertThatThrownBy(() -> this.manager.updateWorkspace(this.tenant, old, copy(old, "p-1")).block()).hasMessageContaining("UNAUTHORIZED");
        Mockito.verify(this.workspaces, Mockito.never()).updateWorkspace(ArgumentMatchers.any(), ArgumentMatchers.any());

        this.granted.add(CommonActions.PROJECT + ":p-1:" + CommonActions.PROJECT_EDIT);
        assertThat(this.manager.updateWorkspace(this.tenant, old, copy(old, "p-1")).block().getProjectId()).isEqualTo("p-1");
    }

    private static Workspace copy(Workspace old, String projectId) {
        Workspace patched = new Workspace();
        patched.setId(old.getId());
        patched.setType(old.getType());
        patched.setProjectId(projectId);
        return patched;
    }
}
