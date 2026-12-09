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
 * La dernière activité d'un espace (dette 58), notée AU PLUS une fois par fenêtre et par espace :
 * le relais signale chaque requête et chaque trame, et une écriture en base par requête coûterait
 * plus que le relais lui-même. La fenêtre est tenue en mémoire, par réplique : à deux répliques,
 * deux écritures par fenêtre au pire. L'arrêt sur inactivité se compte en heures, une minute de
 * retard ne change rien.
 */
@Slf4j
@Service
public class WorkspaceActivityManager implements WorkspaceActivityInputPort {

    private final WorkspaceRepositoryAdapter workspaceRepositoryAdapter;
    private final InstantFactory instantFactory;
    private final Duration window;
    /** {@code <locataire>/<espace>} → instant de la dernière écriture demandée. */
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
                    log.warn("espace {} : dernière activité non notée : {}", workspaceId, e.toString());
                    return Mono.empty();
                });
    }
}
