package graal.systems.system.adapter;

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
import graal.systems.system.Runtime;
import graal.systems.system.RuntimeVersion;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface RuntimeMetadataRepositoryAdapter {

    Mono<Runtime> createRuntime(Tenant tenant, Runtime runtime);

    Mono<Void> deleteRuntimeById(Tenant tenant, String id);

    Flux<Dependency> findDependenciesByRuntimeVersionId(Tenant tenant, String runtimeVersionId);

    Flux<Runtime> findRuntimes(Tenant tenant);

    Mono<Runtime> findRuntimeById(Tenant tenant, String id);

    Flux<RuntimeVersion> findVersionsByRuntimeId(Tenant tenant, String runtimeId);

    Mono<RuntimeVersion> findVersionByRuntimeIdAndRuntimeVersionId(Tenant tenant, String runtimeId, String runtimeVersionId);

    Mono<Runtime> updateRuntime(Tenant tenant, Runtime runtime);

    Mono<RuntimeVersion> updateRuntimeVersion(Tenant tenant, Runtime runtime, RuntimeVersion runtimeVersion);

    Mono<Void> deleteVersionByRuntimeIdAndRuntimeVersionId(Tenant tenant, String runtimeId, String versionId);
    Mono<Void> deleteVersionByRuntimeId(Tenant tenant, String runtimeId);

    Mono<RuntimeVersion> createVersionForRuntime(Tenant tenant, String runtimeId, RuntimeVersion runtimeVersion);

    /** ADR 0097: the declared dependencies of a version, written with it (one row per package). */
    default Mono<Void> createDependencies(Tenant tenant, String runtimeVersionId, java.util.List<Dependency> dependencies) {
        return Mono.empty();
    }

    /** ADR 0097: the dependencies of a deleted version go with it. */
    default Mono<Void> deleteDependenciesByRuntimeVersionId(Tenant tenant, String runtimeVersionId) {
        return Mono.empty();
    }

    /** ADR 0097: the build Job of a tenant runtime, set at the first build. */
    default Mono<Void> setJobId(Tenant tenant, String runtimeId, String jobId) {
        return Mono.empty();
    }

    /**
     * ADR 0097: the produced image (pinned by digest) and the run that produced it, in the version of a
     * runtime OF THIS TENANT; nothing (0 rows) if the version is not theirs.
     */
    default Mono<Long> recordVersionImage(Tenant tenant, String runtimeId, String versionId, String image, String buildId) {
        return Mono.just(0L);
    }
}
