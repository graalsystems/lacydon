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
 * Le corps de {@code POST /datawarehouses/{id}/queries} (ADR 0020 §5) : une instruction de LECTURE,
 * la taille de la page ({@code limit}, plafonnée par {@code graal.datawarehouse.query.max-rows}) et
 * son numéro ({@code page}, à partir de 0).
 */
@Data
public class DataWarehouseQuery implements Serializable {
    private String sql;
    private Integer limit;
    private Integer page;
}
