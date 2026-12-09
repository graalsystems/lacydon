// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.adapter;

import graal.systems.core.Tenant;
import graal.systems.system.LogEntry;
import java.util.List;
import reactor.core.publisher.Mono;

/**
 * L'archive du journal d'un run, dans le stockage objet du locataire : ce que Kubernetes garde
 * disparaît avec les pods (TTL d'une heure, tout de suite à l'annulation et pour les membres Spark ou
 * Flink). Une archive par run, toutes sources, dans l'ordre.
 */
public interface RunLogArchiveAdapter {

    boolean isSupported(Tenant tenant);

    Mono<Void> write(Tenant tenant, String projectId, String runId, List<LogEntry> entries);

    /** Vide si le run n'a pas d'archive. */
    Mono<List<LogEntry>> read(Tenant tenant, String projectId, String runId);

    Mono<Void> delete(Tenant tenant, String projectId, String runId);
}
