package graal.systems.system;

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

import lombok.Data;

import java.io.Serializable;

/**
 * The body of {@code POST /datawarehouses/{id}/queries} (ADR 0020 §5): a READ statement,
 * the page size ({@code limit}, capped by {@code graal.datawarehouse.query.max-rows}) and
 * its number ({@code page}, starting at 0).
 */
@Data
public class DataWarehouseQuery implements Serializable {
    private String sql;
    private Integer limit;
    private Integer page;
}
