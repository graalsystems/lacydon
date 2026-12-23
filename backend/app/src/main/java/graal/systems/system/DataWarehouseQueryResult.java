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

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * A result PAGE of a query on a warehouse: the columns (name, engine type), the
 * rows (a list of values per row, in column order), the returned page and its size.
 * {@code truncated} says that rows remain after this page: the console displays it instead of
 * letting one believe it is a total.
 */
@Data
public class DataWarehouseQueryResult implements Serializable {

    private List<Column> columns = new ArrayList<>();
    private List<List<Object>> rows = new ArrayList<>();
    private boolean truncated;
    private int page;
    private int size;
    private long elapsedMs;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Column implements Serializable {
        private String name;
        private String type;
    }
}
