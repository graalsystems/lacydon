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
     * The live log of the run, from {@code cursor}: batches of new lines, status
     * changes, then {@code end} once the run has finished and its log has been read to the end.
     */
    Flux<LogStreamEvent> streamLogs(Tenant tenant, Job job, JobRun jobRun, String cursor);

    /** The whole log of the run: its archive, otherwise what Kubernetes still keeps. */
    Mono<java.util.List<LogEntry>> fullLog(Tenant tenant, Job job, JobRun jobRun);

    Mono<PagedLogs> getLogs(Tenant tenant, Runtime runtime, JobRun jobRun, String cursor);

    Mono<PagedLogs> getLogs(Tenant tenant, Workspace workspace, String cursor);

    Mono<PagedLogs> getLogs(Tenant tenant, DataWarehouse dataWarehouse, String cursor);

    Mono<PagedLogs> getLogs(Tenant tenant, Endpoint endpoint, String cursor);

    Mono<PagedLogs> getLogs(Tenant tenant, Stream stream, String cursor);
}
