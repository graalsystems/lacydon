// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.adapter;

import graal.systems.core.Tenant;
import graal.systems.system.LogEntry;
import java.util.List;
import reactor.core.publisher.Mono;

/**
 * The archive of a run log, in the tenant's object storage: what Kubernetes keeps
 * disappears with the pods (TTL of one hour, immediately on cancellation and for Spark or
 * Flink members). One archive per run, all sources, in order.
 */
public interface RunLogArchiveAdapter {

    boolean isSupported(Tenant tenant);

    Mono<Void> write(Tenant tenant, String projectId, String runId, List<LogEntry> entries);

    /** Empty if the run has no archive. */
    Mono<List<LogEntry>> read(Tenant tenant, String projectId, String runId);

    Mono<Void> delete(Tenant tenant, String projectId, String runId);
}
