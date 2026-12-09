package graal.systems.ai.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * Une requête de LECTURE sur un entrepôt du locataire, exécutée SOUS L'IDENTITÉ DE L'APPELANT par le
 * port de {@code system} ({@code queryDataWarehouse}) : ses droits, sa garde « lecture seule » et ses
 * plafonds s'appliquent tels quels (pont d'{@code app}).
 */
public interface DataQueryAdapter {

    /** Une page de résultat : colonnes et lignes. */
    record Result(List<String> columns, List<String> types, List<List<Object>> rows, boolean truncated) {
    }

    /** @param datawarehouseId {@code null} : l'entrepôt {@code trino} de la plateforme pour ce locataire */
    Mono<Result> query(Tenant tenant, String datawarehouseId, String sql, int limit);
}
