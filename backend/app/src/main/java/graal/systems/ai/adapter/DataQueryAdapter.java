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
 * A READ query on a tenant warehouse, executed UNDER THE CALLER'S IDENTITY through the
 * {@code system} port ({@code queryDataWarehouse}): its permissions, its "read-only" guard and its
 * caps apply as they are ({@code app} bridge).
 */
public interface DataQueryAdapter {

    /** A result page: columns and rows. */
    record Result(List<String> columns, List<String> types, List<List<Object>> rows, boolean truncated) {
    }

    /** @param datawarehouseId {@code null}: the platform {@code trino} warehouse for this tenant */
    Mono<Result> query(Tenant tenant, String datawarehouseId, String sql, int limit);
}
