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

import graal.systems.security.rbac.ReadableRows;
import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Metadata;
import graal.systems.core.ProductType;
import graal.systems.core.Quotas;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.Tenant;
import graal.systems.core.Usage;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.CommonRoles;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.Endpoint;
import graal.systems.system.GenericUri;
import graal.systems.system.PagedLogs;
import graal.systems.system.Project;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.ActivityRepositoryAdapter;
import graal.systems.system.adapter.EndpointRepositoryAdapter;
import graal.systems.system.adapter.EndpointSchedulerAdapter;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.adapter.UsageRepositoryAdapter;
import graal.systems.system.port.EndpointManagerInputPort;
import graal.systems.system.port.LoggingManagerInputPort;
import graal.systems.system.port.ModelManagerInputPort;
import graal.systems.system.port.QuotaManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static graal.systems.system.domain.EventManager.computeUsageForDuration;

/**
 * Serving endpoints (F7.4, ADR 0063). An endpoint serves ONE version from the model registry
 * ({@code model_id} = {@code <project>.<name>}, {@code model_version}), with {@code replicas} replicas, on
 * an infrastructure; it is created in {@code graal-run} by {@link EndpointSchedulerAdapter} and called
 * by graal-api, the relay.
 *
 * <ul>
 *   <li><strong>Create</strong>: {@code /endpoint/create} on the project; the version must exist and be
 *       READABLE by the caller ({@code ModelManager}), and its model belong to the endpoint's project
 *       (400 {@code ENDPOINT_INVALID} otherwise); an unserved type → 501 before any write; quota
 *       {@code endpoints.max}. If the cluster refuses, the row is removed.</li>
 *   <li><strong>Read</strong>: {@code /endpoint/read} on the endpoint or on the project; the status comes from
 *       the cluster ({@code unknown} if it does not answer: reading does not depend on the permission
 *       on the infrastructure).</li>
 *   <li><strong>Modify</strong>: name, description, tags, {@code replicas} (0 to 10; 0 stops); the
 *       model, its version, the type and the instance type do not change (400).</li>
 *   <li><strong>Call</strong> ({@code proxy/infer}, {@code proxy/metadata}): the READ permission on
 *       the endpoint — querying a model is reading what it knows.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class EndpointManager implements EndpointManagerInputPort {

    private final EndpointRepositoryAdapter endpointRepositoryAdapter;
    private final InstantFactory instantFactory;
    private final SearchOperationAdapter searchOperationAdapter;
    private final QuotaManagerInputPort quotaManagerInputPort;
    private final EndpointSchedulerAdapter endpointSchedulerAdapter;
    private final RbacService rbacService;
    private final UsageRepositoryAdapter usageRepositoryAdapter;
    private final ActivityRepositoryAdapter activityRepositoryAdapter;
    private final ModelManagerInputPort modelManagerInputPort;
    private final LoggingManagerInputPort loggingManagerInputPort;

    static final int MAX_REPLICAS = 10;

    private List<Scope> readScopes(Project project, String endpointId) {
        return List.of(
                Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.ENDPOINT_READ),
                // Before 2026-10-10, this scope carried the PROJECT id: an assignment on the endpoint was of no use.
                Scope.of(CommonActions.ENDPOINT, endpointId, CommonActions.ENDPOINT_READ));
    }

    @Override
    public Mono<Page<Endpoint>> findEndpoints(Tenant tenant, Project project, Pageable pageable) {
        return ReadableRows.ask(this.rbacService, tenant, CommonActions.ENDPOINT, CommonActions.ENDPOINT_READ,
                        CommonActions.ENDPOINT_READ)
                .flatMap(readable -> this.endpointRepositoryAdapter.findEndpoints(tenant, project, pageable, readable))
                .doOnNext(page -> page.getContent().forEach(e -> setPublicUrl(project, e)));
    }

    /** The row, under the read permission, without querying the cluster. */
    private Mono<Endpoint> readable(Tenant tenant, Project project, String id) {
        return this.rbacService.doIfAnyPermissions(tenant, readScopes(project, id),
                this.endpointRepositoryAdapter.findEndpointById(tenant, project, id));
    }

    @Override
    public Mono<Endpoint> findEndpointById(Tenant tenant, Project project, String id) {
        return readable(tenant, project, id)
                .flatMap(endpoint -> this.endpointSchedulerAdapter.findStatus(tenant, project, endpoint)
                        .onErrorResume(e -> {
                            log.debug("Endpoint {}: status unreadable ({})", id, e.getMessage());
                            return Mono.just("unknown");
                        })
                        .defaultIfEmpty("unknown")
                        .map(status -> {
                            endpoint.setStatus(status);
                            setPublicUrl(project, endpoint);
                            return endpoint;
                        }));
    }

    @Override
    public Mono<Endpoint> readEndpoint(Tenant tenant, Project project, String id) {
        return this.rbacService.doIfAnyPermissions(tenant,
                List.of(
                        Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.ENDPOINT_READ),
                        Scope.of(CommonActions.ENDPOINT, id, CommonActions.ENDPOINT_READ)
                ),
                this.endpointRepositoryAdapter.findEndpointById(tenant, project, id));
    }

    @Override
    public Mono<JsonNode> callProxyMetadata(Tenant tenant, Project project, String endpointId) {
        return readable(tenant, project, endpointId)
                .flatMap(endpoint -> this.endpointSchedulerAdapter.metadata(tenant, project, endpoint));
    }

    @Override
    public Mono<JsonNode> callProxyInfer(Tenant tenant, Project project, String endpointId, JsonNode inputs) {
        return readable(tenant, project, endpointId)
                .flatMap(endpoint -> {
                    if (inputs == null || !inputs.isObject()) {
                        return Mono.error(StandardErrorCodes.ENDPOINT_INFERENCE_INVALID.wrapAsException("the body must be a JSON object"));
                    }
                    return this.endpointSchedulerAdapter.infer(tenant, project, endpoint, inputs);
                });
    }

    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, Project project, String endpointId, String cursor) {
        return readable(tenant, project, endpointId)
                .flatMap(endpoint -> this.loggingManagerInputPort.getLogs(tenant, endpoint, cursor)
                        // Without remote logging (default fallback): the pod logs, through the scheduler.
                        .switchIfEmpty(Mono.defer(() -> this.endpointSchedulerAdapter.getLogs(tenant, project, endpoint, cursor))));
    }

    /** The call address: graal-api's relayed route (the pod is never exposed). */
    private void setPublicUrl(Project project, Endpoint endpoint) {
        endpoint.setPublicUrl("/api/v1/projects/" + project.getId() + "/endpoints/" + endpoint.getId() + "/proxy/infer");
    }

    /** What creation requires, BEFORE the permission on the model and any write. */
    static Mono<Void> checkCreation(Project project, Endpoint endpoint) {
        if (endpoint.getName() == null || endpoint.getName().isBlank()) {
            return Mono.error(SharedErrorCodes.MISSING_PARAMETER.wrapAsException("name"));
        }
        if (endpoint.getType() == null || endpoint.getType().isBlank()) {
            return Mono.error(SharedErrorCodes.MISSING_PARAMETER.wrapAsException("type"));
        }
        if (endpoint.getModelId() == null || endpoint.getModelId().isBlank()) {
            return Mono.error(SharedErrorCodes.MISSING_PARAMETER.wrapAsException("model_id"));
        }
        if (endpoint.getModelVersion() == null || endpoint.getModelVersion().isBlank()) {
            return Mono.error(SharedErrorCodes.MISSING_PARAMETER.wrapAsException("model_version"));
        }
        if (endpoint.getInfrastructureId() == null || endpoint.getInfrastructureId().isBlank()) {
            return Mono.error(SharedErrorCodes.MISSING_PARAMETER.wrapAsException("infrastructure_id"));
        }
        if (endpoint.getInstanceType() == null || endpoint.getInstanceType().isBlank()) {
            return Mono.error(SharedErrorCodes.MISSING_PARAMETER.wrapAsException("instance_type"));
        }
        if (endpoint.getReplicas() != null && (endpoint.getReplicas() < 0 || endpoint.getReplicas() > MAX_REPLICAS)) {
            return Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("replicas", "an integer from 0 to " + MAX_REPLICAS,
                    String.valueOf(endpoint.getReplicas())));
        }
        // The registry id is `<project>.<name>` (ADR 0042): a model from another project is not served here.
        if (!endpoint.getModelId().startsWith(project.getId() + ".")) {
            return Mono.error(StandardErrorCodes.ENDPOINT_INVALID.wrapAsException("the model must belong to the project of the endpoint"));
        }
        return Mono.empty();
    }

    @Override
    public Mono<Endpoint> createEndpoint(Tenant tenant, Project project, Endpoint endpoint) {
        return this.rbacService.doIfAnyPermissions(tenant,
                        List.of(Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.ENDPOINT_CREATE)),
                        checkCreation(project, endpoint)
                                .then(this.endpointSchedulerAdapter.validate(tenant, project, endpoint))
                                // The version must exist and be read UNDER THE CALLER'S PERMISSION: one does not serve what one cannot read.
                                .then(this.modelManagerInputPort.findModelVersion(tenant, endpoint.getModelId(), endpoint.getModelVersion())
                                        .switchIfEmpty(Mono.error(() -> StandardErrorCodes.ENDPOINT_INVALID.wrapAsException(
                                                "model " + endpoint.getModelId() + " version " + endpoint.getModelVersion() + " not found"))))
                                .then(this.quotaManagerInputPort.canUpdateQuota(tenant, Quotas.ENDPOINTS_MAX, 1))
                                .flatMap(b -> {
                                    if (!b.getT1()) {
                                        return Mono.error(StandardErrorCodes.QUOTA_EXCEEDED.wrapAsException("endpoints", b.getT2(), b.getT3(), b.getT4()));
                                    }
                                    Instant now = this.instantFactory.now();
                                    endpoint.setUpdated(now);
                                    endpoint.setCreated(now);
                                    if (endpoint.getMetadata() == null) {
                                        endpoint.setMetadata(new Metadata());
                                    }
                                    endpoint.setId(UUID.randomUUID().toString());
                                    if (endpoint.getReplicas() == null) {
                                        endpoint.setReplicas(1);
                                    }
                                    if (endpoint.getVersion() == null || endpoint.getVersion().isBlank()) {
                                        endpoint.setVersion(endpoint.getModelVersion());
                                    }
                                    if (endpoint.getUri() == null) {
                                        GenericUri uri = new GenericUri();
                                        uri.setPath("models:/" + endpoint.getModelId() + "/" + endpoint.getModelVersion());
                                        endpoint.setUri(uri);
                                    }
                                    return (endpoint.getOwner() != null && !endpoint.getOwner().isBlank() ? Mono.just(endpoint.getOwner()) : owner()).flatMap(owner -> {
                                        endpoint.setOwner(owner);
                                        setPublicUrl(project, endpoint);
                                        return this.endpointRepositoryAdapter.createEndpoint(tenant, project, endpoint)
                                                .flatMap(created -> this.endpointSchedulerAdapter.create(tenant, project, endpoint)
                                                        // The cluster refuses: the row goes, the error remains the cluster's.
                                                        .onErrorResume(e -> this.endpointRepositoryAdapter.deleteEndpoint(tenant, project, endpoint)
                                                                .onErrorResume(cleanup -> Mono.empty())
                                                                .then(Mono.error(e))))
                                                .flatMap(r -> activity(tenant, project, r))
                                                .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p))
                                                .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.ENDPOINTS_MAX, 1).thenReturn(p));
                                    });
                                }))
                .flatMap(p -> this.rbacService.assignForCurrentUser(tenant, CommonRoles.ENDPOINT_OWNER, CommonActions.ENDPOINT, p.getId()).thenReturn(p));
    }

    /** The owner: the user, otherwise the azp of the machine token (like the other resources). */
    private Mono<String> owner() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .map(a -> {
                    InternalAuthentication authentication = (InternalAuthentication) a;
                    if (AuthenticationType.USER.equals(authentication.getType()) && authentication.getUser() != null) {
                        return authentication.getUser().getId();
                    }
                    return Objects.toString(authentication.getName(), "graal");
                })
                .defaultIfEmpty("graal");
    }

    private Mono<Endpoint> activity(Tenant tenant, Project project, Endpoint endpoint) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .flatMap(a -> {
                    InternalAuthentication authentication = (InternalAuthentication) a;
                    if (AuthenticationType.USER.equals(authentication.getType())) {
                        return this.activityRepositoryAdapter.createEndpoint(tenant, authentication.getUser(), project, endpoint)
                                .thenReturn(endpoint);
                    }
                    return Mono.just(endpoint);
                })
                .onErrorResume(e -> Mono.just(endpoint))
                .defaultIfEmpty(endpoint);
    }

    /** What a PATCH does not change: the served model, its version, the type, the infrastructure, the instance type. */
    static Mono<Void> checkUpdate(Endpoint oldEndpoint, Endpoint newEndpoint) {
        Map<String, Object[]> immutable = Map.of(
                "model_id", new Object[]{oldEndpoint.getModelId(), newEndpoint.getModelId()},
                "model_version", new Object[]{oldEndpoint.getModelVersion(), newEndpoint.getModelVersion()},
                "type", new Object[]{oldEndpoint.getType(), newEndpoint.getType()},
                "infrastructure_id", new Object[]{oldEndpoint.getInfrastructureId(), newEndpoint.getInfrastructureId()},
                "instance_type", new Object[]{oldEndpoint.getInstanceType(), newEndpoint.getInstanceType()});
        for (Map.Entry<String, Object[]> field : immutable.entrySet()) {
            if (!Objects.equals(field.getValue()[0], field.getValue()[1])) {
                return Mono.error(StandardErrorCodes.ENDPOINT_INVALID.wrapAsException(field.getKey() + " cannot be changed; create a new endpoint"));
            }
        }
        // What the row cannot hold is refused here: the cluster is asked before the row is written.
        String name = newEndpoint.getName();
        if (name == null || name.length() > 255) {
            return Mono.error(StandardErrorCodes.ENDPOINT_INVALID.wrapAsException("name is required (255 characters at most)"));
        }
        if ((name + newEndpoint.getDescription()).indexOf('\0') >= 0) {
            return Mono.error(StandardErrorCodes.ENDPOINT_INVALID.wrapAsException("the character U+0000 can not be stored"));
        }
        Integer replicas = newEndpoint.getReplicas();
        if (replicas == null || replicas < 0 || replicas > MAX_REPLICAS) {
            return Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("replicas", "an integer from 0 to " + MAX_REPLICAS, String.valueOf(replicas)));
        }
        return Mono.empty();
    }

    @Override
    public Mono<Endpoint> updateEndpoint(Tenant tenant, Project project, Endpoint oldEndpoint, Endpoint newEndpoint) {
        if (oldEndpoint.getReplicas() == null) {
            oldEndpoint.setReplicas(1);
        }
        if (newEndpoint.getReplicas() == null) {
            newEndpoint.setReplicas(oldEndpoint.getReplicas());
        }
        newEndpoint.setUpdated(this.instantFactory.now());
        return this.rbacService.doIfAnyPermissions(tenant,
                List.of(
                        Scope.of(CommonActions.ENDPOINT, oldEndpoint.getId(), CommonActions.ENDPOINT_EDIT),
                        Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.ENDPOINT_EDIT)
                ),
                checkUpdate(oldEndpoint, newEndpoint)
                        // The cluster before the row: refused or silent, the row still says what runs and the same request may be
                        // sent again. With the row first, the second attempt had nothing left to change and answered 200.
                        .then(Mono.defer(() -> Objects.equals(oldEndpoint.getReplicas(), newEndpoint.getReplicas()) || newEndpoint.getModelId() == null
                                ? Mono.<Void>empty()
                                : this.endpointSchedulerAdapter.update(tenant, project, newEndpoint)))
                        .then(Mono.defer(() -> this.endpointRepositoryAdapter.updateEndpoint(tenant, project, newEndpoint)))
                        .flatMap(j -> ReactiveSecurityContextHolder.getContext()
                                .map(SecurityContext::getAuthentication)
                                .flatMap(a -> {
                                    InternalAuthentication authentication = (InternalAuthentication) a;
                                    if (AuthenticationType.USER.equals(authentication.getType())) {
                                        return this.activityRepositoryAdapter.updateEndpoint(tenant, authentication.getUser(), project, oldEndpoint, newEndpoint);
                                    }
                                    return Mono.<Void>empty();
                                })
                                .onErrorResume(e -> Mono.empty())
                                .then(this.searchOperationAdapter.update(tenant, j))
                                .then(Mono.fromSupplier(() -> {
                                    setPublicUrl(project, j);
                                    return j;
                                })))
        );
    }

    @Override
    public Mono<Endpoint> deleteEndpointById(Tenant tenant, Project project, String id) {
        return this.rbacService.doIfAnyPermissions(tenant,
                        List.of(
                                Scope.of(CommonActions.ENDPOINT, id, CommonActions.ENDPOINT_DELETE),
                                Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.ENDPOINT_DELETE)
                        ),
                        this.endpointRepositoryAdapter.findEndpointById(tenant, project, id)
                                .flatMap(endpoint -> this.endpointRepositoryAdapter.deleteEndpoint(tenant, project, endpoint)
                                        .then(this.endpointSchedulerAdapter.delete(tenant, project, endpoint)
                                                // The row is gone: an unreachable cluster does not bring it back (cleanup by labels remains possible).
                                                .onErrorResume(e -> {
                                                    log.warn("Endpoint {} deleted from the database, cluster objects not deleted: {}", id, e.getMessage());
                                                    return Mono.empty();
                                                }))
                                        .then(ReactiveSecurityContextHolder.getContext()
                                                .map(SecurityContext::getAuthentication)
                                                .flatMap(a -> {
                                                    InternalAuthentication authentication = (InternalAuthentication) a;
                                                    if (AuthenticationType.USER.equals(authentication.getType())) {
                                                        return this.activityRepositoryAdapter.deleteEndpoint(tenant, authentication.getUser(), project, endpoint);
                                                    }
                                                    return Mono.<Void>empty();
                                                })
                                                .onErrorResume(e -> Mono.empty()))
                                        .then(this.searchOperationAdapter.delete(tenant, endpoint))
                                        .then(this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.ENDPOINTS_MAX, -1))
                                        .then(createUsage(tenant, project, endpoint)
                                                .onErrorResume(e -> {
                                                    log.error("Can not create instance usage", e);
                                                    return Mono.empty();
                                                }))
                                        .thenReturn(endpoint)
                                ))
                // Debt 17: the assignments carried by the resource go with it.
                .flatMap(deleted -> this.rbacService.forgetResource(tenant, CommonActions.ENDPOINT, deleted.getId()).thenReturn(deleted));
    }

    /**
     * The LAST period of the endpoint, on its deletion (2026-10-26): from the end of the period already
     * billed (monthly closing, {@code UsagePeriodCloser}) — failing that its creation — to now.
     */
    private Mono<Void> createUsage(Tenant tenant, Project project, Endpoint endpoint) {
        return UsagePeriods.close(this.usagePeriodRepositoryAdapter, this.usageRepositoryAdapter, tenant,
                UsagePeriods.endpoint(endpoint, project.getId()), this.instantFactory.now());
    }

    /** How far each resource has been billed (2026-10-26); absent from the tests that build this manager by hand. */
    private graal.systems.system.adapter.UsagePeriodRepositoryAdapter usagePeriodRepositoryAdapter;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setUsagePeriodRepositoryAdapter(graal.systems.system.adapter.UsagePeriodRepositoryAdapter usagePeriodRepositoryAdapter) {
        this.usagePeriodRepositoryAdapter = usagePeriodRepositoryAdapter;
    }
}
