// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.port;

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

/** Archive du journal d'un run à sa fin, avant que Kubernetes ne l'emporte (RunEventWatcher). */
public interface RunLogArchiveInputPort {

    /** Au mieux : un échec est journalisé, jamais propagé (le ménage du run ne doit pas en dépendre). */
    Mono<Void> archive(Tenant tenant, String jobId, String runId);
}
