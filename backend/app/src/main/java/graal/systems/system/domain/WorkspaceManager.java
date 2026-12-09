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
import reactor.util.function.Tuples;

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

    private final WorkspaceRepositoryAdapter workspaceRepositoryAdapter;
    private final InstantFactory instantFactory;
    private final SearchOperationAdapter searchOperationAdapter;
    private final QuotaManagerInputPort quotaManagerInputPort;
    private final WorkspaceSchedulerAdapter workspaceSchedulerAdapter;
    private final RbacService rbacService;
    /**
     * Le domaine des espaces : chacun est servi par graal-api sur SON hôte,
     * {@code https://<id>.<domaine>/} (ADR 0028). Vide : pas d'adresse, la console n'ouvre rien.
     */
    @Setter
    @Value("${platform.workspace.domain:}")
    private String workspaceDomain = "";
    private final UsageRepositoryAdapter usageRepositoryAdapter;
    private final ProjectRepositoryAdapter projectRepositoryAdapter;
    /**
     * F8.12 / SEC-12 (2026-10-10) : la creation et la reprise d'un espace sont refusees par la somme
     * des ressources du locataire. Injecte par setter (facultatif) : les bancs unitaires qui construisent
     * le gestionnaire a la main n'ont pas de quotas, l'application en a toujours un.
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
                workspace -> this.workspaceSchedulerAdapter.findStatus(tenant, workspace).map(s -> Tuples.of(workspace, s))
                        .flatMap(t2 -> {
                            Workspace found = t2.getT1();

                            found.setStatus(t2.getT2());
                            found.setPublicUrl(publicUrl(this.workspaceDomain, found.getId()));
                            return Mono.just(found);
                        }));
    }

    /** ADR 0053 : la lecture sans statut du pod — même droit que {@link #findWorkspaceById}. */
    @Override
    public Mono<Workspace> readWorkspace(Tenant tenant, String id) {
        return onWorkspace(tenant, id, CommonActions.WORKSPACE_READ, CommonActions.PROJECT_READ, Mono::just);
    }

    /**
     * L'espace qu'on OUVRE (ADR 0028) : {@code /workspace/edit} sur cet espace — y entrer, c'est y
     * exécuter du code, la lecture ne suffit pas — ou, s'il est rattaché à un projet, {@code /project/edit}
     * sur ce projet (dette 41). Ne lit ni l'infrastructure ni le statut du pod : c'est le relais qui
     * découvrira si l'espace répond.
     */
    @Override
    public Mono<Workspace> openWorkspace(Tenant tenant, String id) {
        return onWorkspace(tenant, id, CommonActions.WORKSPACE_EDIT, CommonActions.PROJECT_EDIT, Mono::just);
    }

    /**
     * Démarre l'espace (dette 58) : remet son Deployment à une réplique. Même droit que l'ouverture.
     * F8.12 (2026-10-10) : un espace ARRÊTÉ qu'on reprend passe d'abord les quotas de ressources
     * ({@link WorkspaceQuotaGuard}, verrou du locataire tenu jusqu'au commit) ; un espace déjà en marche
     * n'est ni recompté ni refusé (le démarrage est idempotent).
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
                                // SEC-12 : l'espace repris compte de nouveau dans la somme des ressources du
                                // locataire — noté AVANT le démarrage, pour qu'un échec le laisse compté plutôt
                                // qu'oublié ; et le début de sa période de marche est posé (F8.12).
                                : admit(tenant, workspace).then(Mono.defer(() ->
                                this.workspaceRepositoryAdapter.markWorkspaceStarted(tenant, workspace.getId(), this.instantFactory.now()))))
                        .then(this.workspaceSchedulerAdapter.start(tenant, workspace))
                        // Démarré = actif maintenant (dette 58) : sinon l'arrêt sur inactivité le couperait au balayage suivant.
                        .then(Mono.defer(() -> this.workspaceRepositoryAdapter.touchWorkspace(tenant.getId(), workspace.getId(), this.instantFactory.now())))
                        .thenReturn(workspace));
    }

    /**
     * Arrête l'espace (dette 58) : son Deployment passe à zéro réplique ; les fichiers de l'espace restent.
     * L'état voulu est noté APRÈS l'arrêt réussi (SEC-12) : l'espace ne sort des quotas qu'arrêté.
     */
    @Override
    public Mono<Workspace> stopWorkspace(Tenant tenant, String id) {
        return onWorkspace(tenant, id, CommonActions.WORKSPACE_EDIT, CommonActions.PROJECT_EDIT,
                workspace -> this.workspaceRepositoryAdapter.findRunningSince(tenant, workspace.getId())
                        .map(Optional::of)
                        .defaultIfEmpty(Optional.empty())
                        .flatMap(since -> this.workspaceSchedulerAdapter.stop(tenant, workspace)
                                .then(this.workspaceRepositoryAdapter.markWorkspaceStopped(tenant, workspace.getId(), true))
                                // F8.12 : la période de marche qui s'achève est facturée maintenant, pas à la
                                // suppression ; un espace déjà arrêté n'est pas refacturé.
                                .then(since.map(start -> billRunningPeriod(tenant, workspace, start)).orElseGet(Mono::empty)))
                        .thenReturn(workspace));
    }

    /**
     * Le droit sur un espace (dette 41) : {@code workspaceAction} sur l'espace, OU {@code projectAction}
     * sur son projet s'il est rattaché à un projet. La ligne est lue d'abord (bornée au locataire) pour
     * connaître le projet ; une ligne absente se contrôle sur l'espace seul — un utilisateur sans droit
     * reçoit le même refus qu'avant, que l'espace existe ou non.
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
     * Rattacher un espace à un projet (dette 41) : le projet existe DANS ce locataire (sinon 400
     * {@code PROJECT_NOT_FOUND}, aussi pour le projet d'un autre locataire) et l'appelant peut le
     * modifier — rattacher, c'est ouvrir l'espace à tous ceux qui modifient le projet.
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
        // Un `switch` sur une chaîne nulle lève une NullPointerException : un POST sans `type` rendait 500
        // (mesuré sur dev le 2026-10-16). Le type est obligatoire : 400 MISSING_PARAMETER.
        if (StringUtils.isBlank(workspace.getType())) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("type"));
        }
        switch (workspace.getType()) {
            case "vscode":
            case "jupyter":
            // ADR 0028 : le 3e type servi par l'ordonnanceur et le relais (bfbf51c6) ; refusé ici jusqu'au 2026-10-16.
            case "rstudio":
            case "superset":
            case "metabase":
            case "zeppelin":
            case "grafana":
            case "sas-studio":
            case "livecoding":
            // Le noyau d'une SESSION interactive (ADR 0042 §5) : graal_kernel_server.py dans l'image jupyter.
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
            // Les versions des images de runtime-images/ servies depuis le 2026-10-19 (ADR 0028).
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

                                                                        // F8.12 / SEC-12 : refusé par la somme des ressources AVANT
                                                                        // toute écriture (verrou du locataire jusqu'au commit).
                                                                        return admit(tenant, workspace)
                                                                                .then(Mono.defer(() -> this.workspaceRepositoryAdapter.createWorkspace(tenant, workspace)))
                                                                                .onErrorStop()
                                                                                // L'origine publique de l'espace (ADR 0028) : certains outils
                                                                                // la veulent au démarrage (Zeppelin : origines WebSocket admises).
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

        // Le refus était CONSTRUIT puis jeté (`Mono.error(...)` en instruction, sans `return`) : un PATCH
        // changeait le type en silence, et des options absentes sortaient en NPE, donc 500 (2026-10-03,
        // NoDiscardedErrorTest).
        if (!java.util.Objects.equals(oldWorkspace.getType(), newWorkspace.getType())) {
            return Mono.error(StandardErrorCodes.WORKSPACE_INVALID.wrapAsException("type can not be changed"));
        }

        newWorkspace.setUpdated(this.instantFactory.now());
        // Dette 41 : l'espace se modifie aussi par qui modifie son projet ; un CHANGEMENT de projet exige
        // de pouvoir modifier le nouveau (et qu'il soit de ce locataire).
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
                                        // F8.12 : seule la période de marche EN COURS reste à facturer (les
                                        // précédentes l'ont été à chaque arrêt) ; arrêté, rien.
                                        .then(since.map(start -> billRunningPeriod(tenant, workspace, start)).orElseGet(Mono::empty))
                                        .thenReturn(workspace))
                        ))
                // Dette 17 : les affectations portées par la ressource partent avec elle.
                .flatMap(deleted -> this.rbacService.forgetResource(tenant, CommonActions.WORKSPACE, deleted.getId()).thenReturn(deleted));
    }

    @Override
    public Mono<Void> uploadFile(Tenant tenant, Workspace workspace, String path, Flux<Blob> data) {
        return this.workspaceSchedulerAdapter.uploadFile(tenant, workspace, path, data);
    }

    /**
     * F8.12 (2026-10-10) : l'usage d'une période de marche (minutes d'instance de {@code instanceType}),
     * rattaché à l'espace ET à son projet — c'est ce qui le fait entrer dans les coûts du projet
     * ({@code GET /costs?for=project}, {@code GET /costs/projects}). Un échec est journalisé, jamais
     * propagé : il ne doit pas faire échouer l'arrêt ou la suppression qui le déclenche.
     */
    private Mono<Void> billRunningPeriod(Tenant tenant, Workspace workspace, Instant since) {
        // 2026-10-26 : la période part de la fin de celle déjà facturée (clôture mensuelle, UsagePeriodCloser)
        // si elle est postérieure à la mise en marche ; réservée avant d'être écrite (jamais deux fois).
        return UsagePeriods.close(this.usagePeriodRepositoryAdapter, this.usageRepositoryAdapter, tenant,
                UsagePeriods.workspace(workspace, since), this.instantFactory.now());
    }

    /** Jusqu'où chaque ressource a été facturée (2026-10-26) ; absent des tests qui construisent ce gestionnaire à la main. */
    private graal.systems.system.adapter.UsagePeriodRepositoryAdapter usagePeriodRepositoryAdapter;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setUsagePeriodRepositoryAdapter(graal.systems.system.adapter.UsagePeriodRepositoryAdapter usagePeriodRepositoryAdapter) {
        this.usagePeriodRepositoryAdapter = usagePeriodRepositoryAdapter;
    }

    /** L'adresse publique de l'espace {@code workspaceId}, servi par graal-api sur son hôte (ADR 0028). */
    static String publicUrl(String workspaceDomain, String workspaceId) {
        return WorkspaceHosts.normalize(workspaceDomain).isEmpty() ? null : WorkspaceHosts.origin(workspaceId, workspaceDomain) + "/";
    }
}
