// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.port;

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

/** Archives a run's log at its end, before Kubernetes takes it away (RunEventWatcher). */
public interface RunLogArchiveInputPort {

    /** Best effort: a failure is logged, never propagated (the run cleanup must not depend on it). */
    Mono<Void> archive(Tenant tenant, String jobId, String runId);
}
