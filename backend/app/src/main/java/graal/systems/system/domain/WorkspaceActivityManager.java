package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.date.InstantFactory;
import graal.systems.system.adapter.WorkspaceRepositoryAdapter;
import graal.systems.system.port.WorkspaceActivityInputPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * The last activity of a workspace (debt 58), recorded AT MOST once per window and per workspace:
 * the relay signals every request and every frame, and a database write per request would cost
 * more than the relay itself. The window is held in memory, per replica: with two replicas,
 * two writes per window at worst. The stop on inactivity is counted in hours, a minute of
 * delay changes nothing.
 */
@Slf4j
@Service
public class WorkspaceActivityManager implements WorkspaceActivityInputPort {

    private final WorkspaceRepositoryAdapter workspaceRepositoryAdapter;
    private final InstantFactory instantFactory;
    private final Duration window;
    /** {@code <tenant>/<workspace>} → instant of the last requested write. */
    private final ConcurrentMap<String, Instant> written = new ConcurrentHashMap<>();

    @Autowired
    public WorkspaceActivityManager(WorkspaceRepositoryAdapter workspaceRepositoryAdapter, InstantFactory instantFactory,
                                    @Value("${graal.system.workspace.activity.debounce:PT1M}") Duration window) {
        this.workspaceRepositoryAdapter = workspaceRepositoryAdapter;
        this.instantFactory = instantFactory;
        this.window = window;
    }

    @Override
    public Mono<Void> touch(String tenantId, String workspaceId) {
        Instant now = this.instantFactory.now();
        boolean[] due = {false};
        this.written.compute(tenantId + "/" + workspaceId, (key, last) -> {
            if (last == null || !now.isBefore(last.plus(this.window))) {
                due[0] = true;
                return now;
            }
            return last;
        });
        if (!due[0]) {
            return Mono.empty();
        }
        return this.workspaceRepositoryAdapter.touchWorkspace(tenantId, workspaceId, now)
                .onErrorResume(e -> {
                    log.warn("workspace {}: last activity not recorded: {}", workspaceId, e.toString());
                    return Mono.empty();
                });
    }
}
