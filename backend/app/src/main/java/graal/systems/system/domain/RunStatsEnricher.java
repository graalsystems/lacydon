package graal.systems.system.domain;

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

import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.system.RunStats;
import graal.systems.system.adapter.SlaRepositoryAdapter;
import graal.systems.system.adapter.SlaRepositoryAdapter.Kind;
import graal.systems.system.port.RunStatsInputPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * Complète les compteurs d'un job ou d'un workflow ({@link RunStats}) des statistiques de la fenêtre
 * (lot L5, 2026-10-21) : p50/p95 de durée, taux d'échec, dernier succès. Appelé APRÈS le contrôle de droit
 * du gestionnaire (qui a déjà rendu les compteurs) : jamais de statistique pour qui n'a pas le droit.
 */
@Service
@RequiredArgsConstructor(onConstructor = @__({@Autowired, @Lazy}))
public class RunStatsEnricher implements RunStatsInputPort {

    private final SlaRepositoryAdapter slas;
    private final InstantFactory instantFactory;

    @Override
    public Mono<RunStats> enrich(Tenant tenant, Kind kind, String targetId, RunStats counts, int windowDays) {
        return this.slas.window(tenant.getId(), kind, targetId, this.instantFactory.now().minus(Duration.ofDays(windowDays)))
                .map(w -> RunStatistics.enrich(counts, windowDays, w.finished(), w.lastSuccessAt()))
                .defaultIfEmpty(counts);
    }
}
