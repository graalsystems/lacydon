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

import graal.systems.core.Tenant;
import graal.systems.system.SearchHit;
import graal.systems.system.adapter.EndpointRepositoryAdapter;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.MetaRepositoryAdapter;
import graal.systems.system.adapter.ProjectRepositoryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/**
 * Reads back a resource of the history (audit of 2026-10-25): only what the global search knows how to filter
 * by permission ({@link SearchManager#readScopes}), as a {@link SearchHit} — a summary, never the whole entity.
 *
 * <p>Before, {@code POST /history?type=…&id=…} accepted any id of the tenant and
 * {@code GET /history} returned the entity read from the repository, without permission or view: the internal
 * target of an
 * infrastructure, a job of another project, an identity, a device… A type absent from here is no longer
 * returned.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__({@Autowired, @Lazy}))
public class ResultManager {

    /** The types that the history accepts and returns: those that {@link #enrich} reads back. */
    public static final java.util.List<String> TYPES = java.util.List.of(SearchHit.PROJECT, SearchHit.JOB, SearchHit.WORKFLOW,
            SearchHit.INFRASTRUCTURE, SearchHit.ENDPOINT, SearchHit.CATALOG);

    private final ProjectRepositoryAdapter projectRepositoryAdapter;
    private final JobRepositoryAdapter jobRepositoryAdapter;
    private final InfrastructureRepositoryAdapter infrastructureRepositoryAdapter;
    private final WorkflowRepositoryAdapter workflowRepositoryAdapter;
    private final EndpointRepositoryAdapter endpointRepositoryAdapter;
    private final MetaRepositoryAdapter metaRepositoryAdapter;

    public Mono<SearchHit> enrich(Tenant tenant, String id, String type) {
        return switch (type) {
            case SearchHit.PROJECT -> this.projectRepositoryAdapter.findProjectById(tenant, id)
                    .map(p -> new SearchHit(type, p.getId(), p.getName(), p.getDescription(), null, null, null, p.getUpdated()));
            case SearchHit.JOB -> this.jobRepositoryAdapter.findJobByJobId(tenant, id)
                    .map(j -> new SearchHit(type, j.getId(), j.getName(), j.getDescription(), j.getProjectId(), null, null, j.getUpdated()));
            case SearchHit.WORKFLOW -> this.workflowRepositoryAdapter.findWorkflowById(tenant, id)
                    .map(w -> new SearchHit(type, w.getId(), w.getName(), w.getDescription(), w.getProjectId(), null, null, w.getUpdated()));
            case SearchHit.INFRASTRUCTURE -> this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, id)
                    .map(i -> new SearchHit(type, i.getId(), i.getName(), i.getDescription(), null, null, null, i.getUpdated()));
            case SearchHit.ENDPOINT -> this.endpointRepositoryAdapter.findEndpointById(tenant, id)
                    .map(e -> new SearchHit(type, e.getId(), e.getName(), e.getDescription(), null, null, null, e.getUpdated()));
            case SearchHit.CATALOG -> this.metaRepositoryAdapter.findLayerById(tenant, id)
                    .map(l -> new SearchHit(type, l.getId(), l.getName(), l.getDescription(), null, l.getId(), null, l.getUpdated()));
            default -> Mono.empty();
        };
    }
}
