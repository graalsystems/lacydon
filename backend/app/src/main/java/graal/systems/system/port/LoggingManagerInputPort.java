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

import graal.systems.system.Runtime;
import graal.systems.system.*;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface LoggingManagerInputPort {

    Mono<PagedLogs> getLogs(Tenant tenant, Job job, JobRun jobRun, String cursor);

    /**
     * Le journal du run en direct, depuis {@code cursor} : lots de lignes nouvelles, changements de
     * statut, puis {@code end} une fois le run terminé et son journal lu jusqu'au bout.
     */
    Flux<LogStreamEvent> streamLogs(Tenant tenant, Job job, JobRun jobRun, String cursor);

    /** Le journal entier du run : son archive, sinon ce que Kubernetes garde encore. */
    Mono<java.util.List<LogEntry>> fullLog(Tenant tenant, Job job, JobRun jobRun);

    Mono<PagedLogs> getLogs(Tenant tenant, Runtime runtime, JobRun jobRun, String cursor);

    Mono<PagedLogs> getLogs(Tenant tenant, Workspace workspace, String cursor);

    Mono<PagedLogs> getLogs(Tenant tenant, DataWarehouse dataWarehouse, String cursor);

    Mono<PagedLogs> getLogs(Tenant tenant, Endpoint endpoint, String cursor);

    Mono<PagedLogs> getLogs(Tenant tenant, Stream stream, String cursor);
}
