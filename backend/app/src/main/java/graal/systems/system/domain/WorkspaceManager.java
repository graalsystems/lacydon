package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.StandardErrorCodes;
import graal.systems.system.Workspace;
import graal.systems.system.adapter.ProjectRepositoryAdapter;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.adapter.UsageRepositoryAdapter;
import graal.systems.system.adapter.WorkspaceRepositoryAdapter;
import graal.systems.system.adapter.WorkspaceSchedulerAdapter;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.WorkspaceManagerInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.CommonRoles;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.core.*;
import graal.systems.core.WorkspaceHosts;
import graal.systems.core.date.InstantFactory;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;
import java.util.Map;
import java.util.UUID;

import static graal.systems.system.domain.EventManager.computeUsageForDuration;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class WorkspaceManager implements WorkspaceManagerInputPort {

    /** The state reported when the cluster of the workspace cannot be read. */
    static final String UNKNOWN = "unknown";

    private final WorkspaceRepositoryAdapter workspaceRepositoryAdapter;
    private final InstantFactory instantFactory;
    private final SearchOperationAdapter searchOperationAdapter;
    private final QuotaManagerInputPort quotaManagerInputPort;
    private final WorkspaceSchedulerAdapter workspaceSchedulerAdapter;
    private final RbacService rbacService;
    /**
     * The domain of workspaces: each one is served by graal-api on ITS host,
     * {@code https://<id>.<domain>/} (ADR 0028). Empty: no address, the console opens nothing.
     */
    @Setter
    @Value("${platform.workspace.domain:}")
    private String workspaceDomain = "";
    private final UsageRepositoryAdapter usageRepositoryAdapter;
    private final ProjectRepositoryAdapter projectRepositoryAdapter;
    /**
     * F8.12 / SEC-12 (2026-10-10): creating and resuming a workspace are refused by the sum
     * of the tenant's resources. Injected by setter (optional): the unit benches that build
     * the manager by hand have no quotas, the application always has one.
     */
    @Setter(onMethod_ = @Autowired(required = false))
    private WorkspaceQuotaGuard workspaceQuotaGuard;

    private Mono<Void> admit(Tenant tenant, Workspace workspace) {
        return this.workspaceQuotaGuard == null ? Mono.empty() : this.workspaceQuotaGuard.admit(tenant, workspace);
    }

    @Override
    public Mono<Page<Workspace>> findWorkspaces(Tenant tenant, Pageable pageable) {
        return this.workspaceRepositoryAdapter.findWorkspaces(tenant, pageable)
                .flatMap(i -> Flux.fromIterable(i.getContent())
                        .filterWhen(b -> this.rbacService.hasAnyPermissions(tenant, scopes(b.getId(), b.getProjectId(), CommonActions.WORKSPACE_READ, CommonActions.PROJECT_READ)))
                        .collectList()
                        .map(r -> new PageImpl<>(r, i.getPageable(), i.getTotalElements())));
    }

    @Override
    public Mono<Workspace> findWorkspaceById(Tenant tenant, String id) {
        return onWorkspace(tenant, id, CommonActions.WORKSPACE_READ, CommonActions.PROJECT_READ,
                // The state is read on the infrastructure's cluster. A cluster that does not answer leaves the workspace
                // readable, with an `unknown` state, like an endpoint, a stream or a warehouse: it can still be renamed.
                workspace -> this.workspaceSchedulerAdapter.findStatus(tenant, workspace)
                        .onErrorResume(e -> {
                            log.warn("Workspace {}: status unreadable ({}), reported as unknown", id, e.getClass().getSimpleName());
                            return Mono.just(UNKNOWN);
                        })
                        .defaultIfEmpty(UNKNOWN)
                        .map(status -> {
                            workspace.setStatus(status);
                            workspace.setPublicUrl(publicUrl(this.workspaceDomain, workspace.getId()));
                            return workspace;
                        }));
    }

    /** ADR 0053: reading without the pod status — same permission as {@link #findWorkspaceById}. */
    @Override
    public Mono<Workspace> readWorkspace(Tenant tenant, String id) {
        return onWorkspace(tenant, id, CommonActions.WORKSPACE_READ, CommonActions.PROJECT_READ, Mono::just);
    }

    /**
     * The workspace being OPENED (ADR 0028): {@code /workspace/edit} on this workspace — entering it means
     * executing code in it, reading is not enough — or, if it is attached to a project, {@code /project/edit}
     * on that project (debt 41). Reads neither the infrastructure nor the pod status: it is the relay that
     * will find out whether the workspace answers.
     */
    @Override
    public Mono<Workspace> openWorkspace(Tenant tenant, String id) {
        return onWorkspace(tenant, id, CommonActions.WORKSPACE_EDIT, CommonActions.PROJECT_EDIT, Mono::just);
    }

    /**
     * Starts the workspace (debt 58): sets its Deployment back to one replica. Same permission as opening.
     * F8.12 (2026-10-10): a STOPPED workspace being resumed first passes the resource quotas
     * ({@link WorkspaceQuotaGuard}, tenant lock held until commit); a workspace already running
     * is neither recounted nor refused (starting is idempotent).
     */
    @Override
    @org.springframework.transaction.annotation.Transactional
    public Mono<Workspace> startWorkspace(Tenant tenant, String id) {
        return onWorkspace(tenant, id, CommonActions.WORKSPACE_EDIT, CommonActions.PROJECT_EDIT,
                workspace -> this.workspaceRepositoryAdapter.findRunningSince(tenant, workspace.getId())
                        .map(Optional::of)
                        .defaultIfEmpty(Optional.empty())
                        .flatMap(running -> running.isPresent()
                                ? Mono.<Void>empty()
                                // SEC-12: the resumed workspace counts again in the sum of the tenant's
                                // resources — recorded BEFORE the start, so that a failure leaves it counted rather
                                // than forgotten; and the start of its running period is set (F8.12).
                                : admit(tenant, workspace).then(Mono.defer(() ->
                                this.workspaceRepositoryAdapter.markWorkspaceStarted(tenant, workspace.getId(), this.instantFactory.now()))))
                        .then(this.workspaceSchedulerAdapter.start(tenant, workspace))
                        // Started = active now (debt 58): otherwise the stop on inactivity would cut it at the next sweep.
                        .then(Mono.defer(() -> this.workspaceRepositoryAdapter.touchWorkspace(tenant.getId(), workspace.getId(), this.instantFactory.now())))
                        .thenReturn(workspace));
    }

    /**
     * Stops the workspace (debt 58): its Deployment goes to zero replicas; the workspace files remain.
     * The desired state is recorded AFTER the successful stop (SEC-12): the workspace only leaves the quotas once
     * stopped.
     */
    @Override
    public Mono<Workspace> stopWorkspace(Tenant tenant, String id) {
        return onWorkspace(tenant, id, CommonActions.WORKSPACE_EDIT, CommonActions.PROJECT_EDIT,
                workspace -> this.workspaceRepositoryAdapter.findRunningSince(tenant, workspace.getId())
                        .map(Optional::of)
                        .defaultIfEmpty(Optional.empty())
                        .flatMap(since -> this.workspaceSchedulerAdapter.stop(tenant, workspace)
                                .then(this.workspaceRepositoryAdapter.markWorkspaceStopped(tenant, workspace.getId(), true))
                                // F8.12: the running period that ends is billed now, not on
                                // deletion; a workspace already stopped is not billed again.
                                .then(since.map(start -> billRunningPeriod(tenant, workspace, start)).orElseGet(Mono::empty)))
                        .thenReturn(workspace));
    }

    /**
     * The permission on a workspace (debt 41): {@code workspaceAction} on the workspace, OR {@code projectAction}
     * on its project if it is attached to a project. The row is read first (bounded to the tenant) to
     * know the project; an absent row is checked on the workspace alone — a user without the permission
     * receives the same refusal as before, whether the workspace exists or not.
     */
    private <T> Mono<T> onWorkspace(Tenant tenant, String id, String workspaceAction, String projectAction, Function<Workspace, Mono<T>> then) {
        return this.workspaceRepositoryAdapter.findWorkspaceById(tenant, id)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .flatMap(found -> this.rbacService.doIfAnyPermissions(tenant,
                        scopes(id, found.map(Workspace::getProjectId).orElse(null), workspaceAction, projectAction),
                        Mono.defer(() -> found.map(then).orElseGet(Mono::empty))));
    }

    static List<Scope> scopes(String workspaceId, String projectId, String workspaceAction, String projectAction) {
        List<Scope> scopes = new ArrayList<>();
        scopes.add(Scope.of(CommonActions.WORKSPACE, workspaceId, workspaceAction));
        if (StringUtils.isNotBlank(projectId)) {
            scopes.add(Scope.of(CommonActions.PROJECT, projectId, projectAction));
        }
        return scopes;
    }

    /**
     * Attaching a workspace to a project (debt 41): the project exists IN this tenant (otherwise 400
     * {@code PROJECT_NOT_FOUND}, also for another tenant's project) and the caller can
     * modify it — attaching means opening the workspace to everyone who modifies the project.
     */
    private Mono<Void> canAttach(Tenant tenant, String projectId) {
        if (StringUtils.isBlank(projectId)) {
            return Mono.empty();
        }
        return this.projectRepositoryAdapter.findProjectById(tenant, projectId)
                .switchIfEmpty(Mono.error(StandardErrorCodes.PROJECT_NOT_FOUND.wrapAsException(projectId)))
                .flatMap(project -> this.rbacService.doIfPermission(tenant, CommonActions.PROJECT, project.getId(), CommonActions.PROJECT_EDIT, Mono.just(project)))
                .then();
    }

//    private Mono<User> getUser() {
//        return ReactiveSecurityContextHolder.getContext()
//                .map(SecurityContext::getAuthentication)
//                .map(a -> ((InternalAuthentication) a).getUser());
//    }

    @Override
    @org.springframework.transaction.annotation.Transactional
    public Mono<Workspace> createWorkspace(Tenant tenant, Workspace workspace) {
        // A `switch` on a null string throws a NullPointerException: a POST without `type` returned 500
        // (measured on dev on 2026-10-16). The type is mandatory: 400 MISSING_PARAMETER.
        if (StringUtils.isBlank(workspace.getType())) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("type"));
        }
        switch (workspace.getType()) {
            case "vscode":
            case "jupyter":
            // ADR 0028: the 3rd type served by the scheduler and the relay (bfbf51c6); refused here until 2026-10-16.
            case "rstudio":
            case "superset":
            case "metabase":
            case "zeppelin":
            case "grafana":
            case "sas-studio":
            case "livecoding":
            // The kernel of an interactive SESSION (ADR 0042 §5): graal_kernel_server.py in the jupyter image.
            case "kernel":
                break;
            default:
                return Mono.error(StandardErrorCodes.WORKSPACE_INVALID.wrapAsException("unsupported type " + workspace.getType()));
        }

        String version = switch (workspace.getType()) {
            case "sas-studio" -> "4.98.2-release-1";
            case "vscode" -> "4.9.1-release-1";
            case "jupyter" -> "3.1.1-release-1";
            case "rstudio" -> "4.6.1-release-1";
            // The versions of the runtime-images/ images served since 2026-10-19 (ADR 0028).
            case "superset" -> "6.1.0";
            case "metabase" -> "0.63.18.2";
            case "zeppelin" -> "0.12.1";
            case "grafana" -> "13.2.2";
            case "livecoding" -> "0.11.0-release-2";
            case "kernel" -> "1";
            default -> throw new IllegalStateException("Unexpected value: " + workspace.getType());
        };
        workspace.setVersion(version);

        return
                ReactiveSecurityContextHolder.getContext()
                        .map(SecurityContext::getAuthentication)
                        .flatMap(a ->
                                        this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.WORKSPACE_CREATE,
                                                        canAttach(tenant, workspace.getProjectId()).then(this.quotaManagerInputPort.canUpdateQuota(tenant, Quotas.WORKSPACES_MAX, 1))
                                                                .flatMap(b -> {
                                                                    if (b.getT1()) {
                                                                        Instant now = this.instantFactory.now();
                                                                        workspace.setUpdated(now);
                                                                        workspace.setCreated(now);
                                                                        if (workspace.getMetadata() == null) {
                                                                            workspace.setMetadata(new Metadata());
                                                                        }
                                                                        workspace.setId(UUID.randomUUID().toString());

                                                                        InternalAuthentication authentication = (InternalAuthentication) a;
                                                                        if (AuthenticationType.USER.equals(authentication.getType())) {
                                                                            workspace.setOwner(authentication.getUser().getId());
                                                                        } else if (AuthenticationType.CLIENT.equals(authentication.getType()) && StringUtils.isBlank(workspace.getOwner())) {
                                                                            return Mono.error(StandardErrorCodes.MISSING_OWNER.wrapAsException());
                                                                        }

                                                                        // F8.12 / SEC-12: refused by the sum of resources BEFORE
                                                                        // any write (tenant lock until commit).
                                                                        return admit(tenant, workspace)
                                                                                .then(Mono.defer(() -> this.workspaceRepositoryAdapter.createWorkspace(tenant, workspace)))
                                                                                .onErrorStop()
                                                                                // The public origin of the workspace (ADR 0028): some tools
                                                                                // want it at startup (Zeppelin: admitted WebSocket origins).
                                                                                .doOnNext(created -> workspace.setPublicUrl(publicUrl(this.workspaceDomain, workspace.getId())))
                                                                                .flatMap(workspace1 -> this.workspaceSchedulerAdapter.create(tenant, workspace)
                                                                                        .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p))
                                                                                        .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.WORKSPACES_MAX, 1).thenReturn(p)));
                                                                    }
                                                                    return Mono.error(StandardErrorCodes.QUOTA_EXCEEDED.wrapAsException("workspaces", b.getT2(), b.getT3(), b.getT4()));
                                                                }))
                                                .flatMap(p -> {
                                                    // Assign to a real user, or assign from a client app and use owner
                                                    InternalAuthentication authentication = (InternalAuthentication) a;
                                                    if (AuthenticationType.USER.equals(authentication.getType())) {
                                                        log.debug("Assign for current user {}/{}", authentication.getUser().getId(), authentication.getUser().getFirstname() + " " + authentication.getUser().getLastname());
                                                        return this.rbacService.assignForCurrentUser(tenant, CommonRoles.WORKSPACE_OWNER, CommonActions.WORKSPACE, p.getId()).thenReturn(p);
                                                    }
                                                    log.debug("Assign for owner {}", workspace.getOwner());
                                                    return this.rbacService.assign(
                                                            tenant,
                                                            CommonRoles.WORKSPACE_OWNER,
                                                            authentication.getType().toString().toLowerCase(Locale.ROOT),
                                                            workspace.getOwner(),
                                                            CommonActions.WORKSPACE,
                                                            p.getId()
                                                    ).thenReturn(p);
                                                })
                        );
    }

    @Override
    public Mono<Workspace> updateWorkspace(Tenant tenant, Workspace oldWorkspace, Workspace newWorkspace) {

        // The refusal was BUILT then thrown away (`Mono.error(...)` as a statement, without `return`): a PATCH
        // changed the type silently, and absent options came out as an NPE, hence a 500 (2026-10-03,
        // NoDiscardedErrorTest).
        if (!java.util.Objects.equals(oldWorkspace.getType(), newWorkspace.getType())) {
            return Mono.error(StandardErrorCodes.WORKSPACE_INVALID.wrapAsException("type can not be changed"));
        }

        newWorkspace.setUpdated(this.instantFactory.now());
        // Debt 41: the workspace is also modified by whoever modifies its project; a CHANGE of project requires
        // being able to modify the new one (and that it belongs to this tenant).
        Mono<Void> attach = java.util.Objects.equals(oldWorkspace.getProjectId(), newWorkspace.getProjectId())
                ? Mono.empty()
                : canAttach(tenant, newWorkspace.getProjectId());
        return this.rbacService.doIfAnyPermissions(tenant,
                scopes(oldWorkspace.getId(), oldWorkspace.getProjectId(), CommonActions.WORKSPACE_EDIT, CommonActions.PROJECT_EDIT),
                attach.then(Mono.defer(() -> this.workspaceRepositoryAdapter.updateWorkspace(tenant, newWorkspace)))
                        .flatMap(j -> this.searchOperationAdapter.update(tenant, j).thenReturn(j))
        );
    }

    @Override
    public Mono<Workspace> deleteWorkspaceById(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.WORKSPACE, id, CommonActions.WORKSPACE_DELETE,
                this.workspaceRepositoryAdapter.findWorkspaceById(tenant, id)
                        .flatMap(workspace -> this.workspaceRepositoryAdapter.findRunningSince(tenant, workspace.getId())
                                .map(Optional::of)
                                .defaultIfEmpty(Optional.empty())
                                .flatMap(since -> this.workspaceRepositoryAdapter.deleteWorkspace(tenant, workspace)
                                        .then(this.workspaceSchedulerAdapter.delete(tenant, workspace))
                                        .then(this.searchOperationAdapter.delete(tenant, workspace))
                                        .then(this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.WORKSPACES_MAX, -1))
                                        // F8.12: only the CURRENT running period remains to be billed (the
                                        // previous ones were billed at each stop); stopped, nothing.
                                        .then(since.map(start -> billRunningPeriod(tenant, workspace, start)).orElseGet(Mono::empty))
                                        .thenReturn(workspace))
                        ))
                // Debt 17: the assignments carried by the resource go with it.
                .flatMap(deleted -> this.rbacService.forgetResource(tenant, CommonActions.WORKSPACE, deleted.getId()).thenReturn(deleted));
    }

    @Override
    public Mono<Void> uploadFile(Tenant tenant, Workspace workspace, String path, Flux<Blob> data) {
        return this.workspaceSchedulerAdapter.uploadFile(tenant, workspace, path, data);
    }

    /**
     * F8.12 (2026-10-10): the usage of a running period (instance minutes of {@code instanceType}),
     * attached to the workspace AND to its project — this is what brings it into the project's costs
     * ({@code GET /costs?for=project}, {@code GET /costs/projects}). A failure is logged, never
     * propagated: it must not make the stop or deletion that triggers it fail.
     */
    private Mono<Void> billRunningPeriod(Tenant tenant, Workspace workspace, Instant since) {
        // 2026-10-26: the period starts from the end of the one already billed (monthly closing, UsagePeriodCloser)
        // if it is later than the start; reserved before being written (never twice).
        return UsagePeriods.close(this.usagePeriodRepositoryAdapter, this.usageRepositoryAdapter, tenant,
                UsagePeriods.workspace(workspace, since), this.instantFactory.now());
    }

    /** How far each resource has been billed (2026-10-26); absent from the tests that build this manager by hand. */
    private graal.systems.system.adapter.UsagePeriodRepositoryAdapter usagePeriodRepositoryAdapter;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setUsagePeriodRepositoryAdapter(graal.systems.system.adapter.UsagePeriodRepositoryAdapter usagePeriodRepositoryAdapter) {
        this.usagePeriodRepositoryAdapter = usagePeriodRepositoryAdapter;
    }

    /** The public address of workspace {@code workspaceId}, served by graal-api on its host (ADR 0028). */
    static String publicUrl(String workspaceDomain, String workspaceId) {
        return WorkspaceHosts.normalize(workspaceDomain).isEmpty() ? null : WorkspaceHosts.origin(workspaceId, workspaceDomain) + "/";
    }
}
