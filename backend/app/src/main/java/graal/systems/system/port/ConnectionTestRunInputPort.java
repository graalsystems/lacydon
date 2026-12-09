package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.ConnectionTestResult;
import graal.systems.system.DataConnection;
import graal.systems.system.Project;
import reactor.core.publisher.Mono;

/**
 * Le test d'une connexion {@code http} par un run éphémère dans {@code graal-run} (ADR 0071, addendum du
 * 2026-11-04 ; {@link graal.systems.system.ConnectionTestRuns}), et depuis le lot K4 de l'ADR 0114 (2026-11-25) celui
 * de TOUTE connexion kerbérisée. Appelé par {@code DataConnectionManager} APRÈS le droit ({@code /project/edit}), la
 * garde de destination ({@code http}) et l'ouverture du secret.
 */
public interface ConnectionTestRunInputPort {

    /** Vrai si le test d'une connexion {@code http} passe par un run ({@code graal.connections.test-in-run.enabled}). */
    boolean enabled();

    /**
     * Lance le run du test et attend son résultat, au plus le délai réglé. {@code secret} est la valeur OUVERTE du
     * secret lié, ou {@code null} : elle ne part qu'au Secret du run.
     */
    Mono<ConnectionTestResult> test(Tenant tenant, Project project, DataConnection connection, String secret);

    /**
     * Le même, sur l'infrastructure {@code infrastructureId} quand l'appelant la nomme ({@code infrastructure_id} de
     * {@code POST …/test}, ADR 0114 lot K4 : celle d'où ses runs joignent le KDC et le service), lue sous SON droit
     * ({@code /infrastructure/read}, chemin ordinaire d'un run) ; {@code null} : le choix réglé.
     */
    default Mono<ConnectionTestResult> test(Tenant tenant, Project project, DataConnection connection, String secret, String infrastructureId) {
        return test(tenant, project, connection, secret);
    }
}
