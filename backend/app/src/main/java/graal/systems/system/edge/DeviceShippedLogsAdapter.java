package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.DataWarehouse;
import graal.systems.system.DeviceModes;
import graal.systems.system.Endpoint;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.LogEntry;
import graal.systems.system.PagedLogs;
import graal.systems.system.Stream;
import graal.systems.system.WithTargetAndMetadata;
import graal.systems.system.Workspace;
import graal.systems.system.adapter.RemoteLoggingManagerAdapter;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

/**
 * Les journaux d'un run de device en mode {@code agent} (ADR 0085) : ceux que le device a ENVOYÉS par ses
 * événements {@code log}, rangés dans {@code s_system.device_run_log} (plafonnés par run). Relus par
 * {@code GET /jobs/{id}/runs/{id}/logs} avec la même pagination que l'existant : un curseur opaque en
 * base64 (en-tête {@code X-Cursor}), inchangé quand rien de nouveau n'est arrivé.
 */
@Order(Ordered.HIGHEST_PRECEDENCE)
public class DeviceShippedLogsAdapter implements RemoteLoggingManagerAdapter {

    static final int PAGE = 1000;
    private static final String PREFIX = "edge:";

    private final EdgeStore store;

    public DeviceShippedLogsAdapter(EdgeStore store) {
        this.store = store;
    }

    @Override
    public boolean isSupported(Tenant tenant, WithTargetAndMetadata withTargetAndMetadata) {
        return DeviceModes.isAgent(withTargetAndMetadata);
    }

    /** {@code edge:<id>} en base64 ; un curseur illisible (ou d'un autre adaptateur) repart du début. */
    static long afterId(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return 0L;
        }
        try {
            String decoded = new String(Base64.getDecoder().decode(cursor.trim()), StandardCharsets.UTF_8);
            return decoded.startsWith(PREFIX) ? Math.max(0L, Long.parseLong(decoded.substring(PREFIX.length()))) : 0L;
        } catch (IllegalArgumentException e) {
            return 0L;
        }
    }

    static String cursor(long id) {
        return Base64.getEncoder().encodeToString((PREFIX + id).getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, Job job, JobRun jobRun, WithTargetAndMetadata withTargetAndMetadata, String cursor) {
        long after = afterId(cursor);
        return this.store.logs(tenant.getId(), jobRun.getId(), after, PAGE)
                .collectList()
                .map(lines -> {
                    PagedLogs page = new PagedLogs();
                    page.setLogs(lines.stream().map(line -> {
                        LogEntry entry = new LogEntry();
                        entry.setAt(line.at());
                        entry.setMessage(line.line());
                        entry.setSource(line.stream() == null ? "device" : line.stream());
                        entry.setLevel("stderr".equalsIgnoreCase(line.stream()) ? "error" : "info");
                        return entry;
                    }).toList());
                    // Rien de neuf : le curseur reçu reste le bon (comme KubernetesJobSchedulerAdapter#getLogs).
                    page.setCursor(lines.isEmpty() ? cursor : cursor(lines.get(lines.size() - 1).id()));
                    return page;
                });
    }

    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, Workspace workspace, WithTargetAndMetadata withTargetAndMetadata, String cursor) {
        return emptyPage(cursor);
    }

    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, Endpoint endpoint, WithTargetAndMetadata withTargetAndMetadata, String cursor) {
        return emptyPage(cursor);
    }

    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, DataWarehouse dataWarehouse, WithTargetAndMetadata withTargetAndMetadata, String cursor) {
        return emptyPage(cursor);
    }

    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, Stream stream, WithTargetAndMetadata withTargetAndMetadata, String cursor) {
        return emptyPage(cursor);
    }

    private static Mono<PagedLogs> emptyPage(String cursor) {
        PagedLogs page = new PagedLogs();
        page.setLogs(List.of());
        page.setCursor(cursor);
        return Mono.just(page);
    }
}
