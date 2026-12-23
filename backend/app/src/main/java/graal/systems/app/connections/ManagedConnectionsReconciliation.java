package graal.systems.app.connections;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.port.ManagedConnectionsInputPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * The BACKFILL of the connections of managed resources (ADR 0108): managed warehouses, streams and buckets
 * created BEFORE the ADR receive their connection from the platform. Once per
 * process, on the LEADER replica (as soon as it becomes one: the election is not necessarily done at
 * {@code ApplicationReadyEvent}), bounded by {@code graal.connections.managed.reconcile-timeout}. Idempotent: a
 * resource that already has its connection is not touched; two leaders during the switchover window do not
 * create two rows (unique indexes). The log only carries COUNTS. {@code
 * graal.connections.managed.reconcile-on-startup=false} switches it off.
 */
@Slf4j
@Component
public class ManagedConnectionsReconciliation {

    private final ObjectProvider<ManagedConnectionsInputPort> port;
    private final ObjectProvider<LeaderElection> leaderElection;
    private final boolean onStartup;
    private final Duration timeout;
    private volatile Disposable running;

    public ManagedConnectionsReconciliation(ObjectProvider<ManagedConnectionsInputPort> port, ObjectProvider<LeaderElection> leaderElection,
                                            @Value("${graal.connections.managed.reconcile-on-startup:true}") boolean onStartup,
                                            @Value("${graal.connections.managed.reconcile-timeout:PT10M}") Duration timeout) {
        this.port = port;
        this.leaderElection = leaderElection;
        this.onStartup = onStartup;
        this.timeout = timeout;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void reconcileOnStartup() {
        ManagedConnectionsInputPort managed = this.port.getIfAvailable();
        if (!this.onStartup || managed == null) {
            return;
        }
        LeaderElection election = this.leaderElection.getIfAvailable(() -> LeaderElection.ALWAYS);
        this.running = election.leadership()
                .filter(Boolean::booleanValue)
                .next()
                .flatMap(leader -> run(managed))
                .subscribe(
                        report -> {
                            if (report.created() + report.removed() + report.failed() > 0) {
                                log.info("Connections of managed resources: {} created, {} already there, {} resource(s) without a project, {} removed, {} failed",
                                        report.created(), report.present(), report.unattached(), report.removed(), report.failed());
                            }
                        },
                        error -> log.error("Backfill of managed resource connections interrupted ({})", error.getClass().getSimpleName()));
    }

    Mono<ManagedConnectionsInputPort.Report> run(ManagedConnectionsInputPort managed) {
        return managed.reconcile().timeout(this.timeout);
    }

    @jakarta.annotation.PreDestroy
    void stop() {
        Disposable current = this.running;
        if (current != null) {
            current.dispose();
        }
    }
}
