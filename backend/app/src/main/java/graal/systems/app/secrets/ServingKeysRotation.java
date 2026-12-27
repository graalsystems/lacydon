package graal.systems.app.secrets;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.EndpointKeys;
import graal.systems.core.SystemAuthentications;
import graal.systems.system.adapter.EndpointRepositoryAdapter;
import graal.systems.system.adapter.EndpointSchedulerAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import javax.net.ssl.SSLException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;

/**
 * The serving endpoints in a rotation of the vault root (ADR 0063): their Deployments carry credentials derived
 * from the root that wrote them. A pass writes them again with the current one and names those that still need a
 * previous root. One that cannot be checked is named too: removing the root might break it. An infrastructure that
 * does not answer is waited for once in a pass: its other endpoints are named without asking.
 */
@Slf4j
@Component
public class ServingKeysRotation {

    /** An endpoint that the removal of a previous root would break. */
    public record Dependent(String tenantId, String endpointId) {
    }

    /** A deployed endpoint and the infrastructure it runs on. */
    record Candidate(String tenantId, String endpointId, String infrastructureId) {
    }

    private static final int AT_A_TIME = 8;
    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    private final DatabaseClient databaseClient;
    private final TenantRegistryAdapter tenants;
    private final EndpointRepositoryAdapter repository;
    private final EndpointSchedulerAdapter scheduler;
    private final EndpointKeys keys;
    private final String issuers;

    public ServingKeysRotation(DatabaseClient databaseClient, TenantRegistryAdapter tenants,
                               EndpointRepositoryAdapter repository, EndpointSchedulerAdapter scheduler, EndpointKeys keys,
                               @Value("${keycloak.issuers:}") String issuers) {
        this.databaseClient = databaseClient;
        this.tenants = tenants;
        this.repository = repository;
        this.scheduler = scheduler;
        this.keys = keys;
        this.issuers = issuers;
    }

    public Mono<List<Dependent>> pass(boolean renew) {
        if (!this.keys.rotating()) {
            return Mono.just(List.of());
        }
        // Only an endpoint with a model and an infrastructure has ever had a Deployment.
        return this.databaseClient.sql("select tenant_id, id, infrastructure_id from s_system.endpoint where model_id <> '' and infrastructure_id <> ''"
                        + " order by tenant_id, id")
                .map((row, meta) -> new Candidate(row.get("tenant_id", String.class), row.get("id", String.class),
                        row.get("infrastructure_id", String.class)))
                .all()
                // In full first: the connection does not wait for the clusters.
                .collectList()
                .flatMap(candidates -> {
                    // The infrastructures that did not answer, for this pass only.
                    Set<String> silent = ConcurrentHashMap.newKeySet();
                    return Flux.fromIterable(candidates)
                            .flatMapSequential(candidate -> depends(candidate, renew, silent).filter(Boolean::booleanValue)
                                    .map(yes -> new Dependent(candidate.tenantId(), candidate.endpointId())), AT_A_TIME)
                            .collectList();
                });
    }

    private Mono<Boolean> depends(Candidate candidate, boolean renew, Set<String> silent) {
        return this.tenants.findTenantById(candidate.tenantId())
                .timeout(TIMEOUT)
                .flatMap(tenant -> this.repository.findEndpointById(tenant, candidate.endpointId())
                        .timeout(TIMEOUT)
                        .flatMap(endpoint -> Mono.defer(() -> {
                            if (silent.contains(candidate.infrastructureId())) {
                                log.warn("Rotation: endpoint {} of tenant {} not checked: infrastructure {} does not answer",
                                        candidate.endpointId(), candidate.tenantId(), candidate.infrastructureId());
                                return Mono.just(true);
                            }
                            return SystemAuthentications.runAsSystem(
                                            this.scheduler.dependsOnPreviousRoot(tenant, endpoint, renew), candidate.tenantId(), this.issuers)
                                    .timeout(TIMEOUT)
                                    .doOnError(e -> {
                                        if (unreachable(e)) {
                                            silent.add(candidate.infrastructureId());
                                        }
                                    });
                        })))
                .onErrorResume(e -> {
                    // The class only: the message of a cluster error may quote the pod template.
                    log.warn("Rotation: endpoint {} of tenant {} cannot be checked ({})", candidate.endpointId(),
                            candidate.tenantId(), e.getClass().getSimpleName());
                    return Mono.just(true);
                });
    }

    /** No answer at all, as opposed to a refusal or an error about one object. */
    private static boolean unreachable(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof TimeoutException || t instanceof SocketException || t instanceof UnknownHostException
                    || t instanceof SocketTimeoutException || t instanceof SSLException) {
                return true;
            }
        }
        return false;
    }
}
