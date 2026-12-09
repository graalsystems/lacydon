package graal.systems.system.port;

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

import graal.systems.system.Dependency;
import graal.systems.system.JobRun;
import graal.systems.system.Runtime;
import graal.systems.system.RuntimeVersion;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface RuntimeManagerInputPort {

    Flux<Runtime> findRuntimes(Tenant tenant);

    Mono<Runtime> findRuntimeById(Tenant tenant, String id);

    Mono<Runtime> createRuntime(Tenant tenant, Runtime runtime);

    Mono<Runtime> deleteRuntimeById(Tenant tenant, String id);

    Mono<JobRun> buildRuntime(Tenant tenant, String id);

    /**
     * ADR 0097 : construit une version d'un runtime du locataire sur une infrastructure ({@code versionId} vide =
     * la plus récente).
     */
    default Mono<JobRun> buildRuntime(Tenant tenant, String id, String versionId, String infrastructureId) {
        return buildRuntime(tenant, id);
    }

    Flux<JobRun> findBuildsForRuntime(Tenant tenant, String id);

    Mono<JobRun> findBuildByRuntimeIdAndBuildId(Tenant tenant, String runtimeId, String buildId);

    Flux<RuntimeVersion> findVersionsByRuntimeId(Tenant tenant, String runtimeId);

    Flux<Dependency> findDependenciesByRuntimeVersionId(Tenant tenant, String runtimeId, String runtimeVersionId);

    Mono<RuntimeVersion> findVersionByRuntimeIdAndRuntimeVersionId(Tenant tenant, String runtimeId, String runtimeVersionId);

    Mono<Runtime> updateRuntime(Tenant tenant, Runtime oldRuntime, Runtime newRuntime);

    Mono<RuntimeVersion> updateRuntimeVersion(Tenant tenant, Runtime runtime, RuntimeVersion oldRuntimeVersion, RuntimeVersion newRuntimeVersion);

    Mono<RuntimeVersion> deleteVersionByRuntimeIdAndRuntimeVersionId(Tenant tenant, String runtimeId, String versionId);

    Mono<RuntimeVersion> createVersionForRuntime(Tenant tenant, String runtimeId, RuntimeVersion runtimeVersion);
}
