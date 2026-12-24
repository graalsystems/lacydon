package graal.systems.system;

/*-
 * #%L
 * Graal Platform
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
 * F1.8 (lot L07): what there is behind a connection. Without {@code object}: the list of objects
 * (tables and views of a database, entries of a folder). With it: the inferred schema of the object and a
 * preview of its first rows ({@code limit}, 100 at most).
 */
@Data
public class ConnectionInspection implements Serializable {

    private String object;
    private String format;
    private List<Entry> objects = new ArrayList<>();
    private List<Column> columns = new ArrayList<>();
    private List<List<Object>> rows = new ArrayList<>();
    private boolean truncated;
    private long elapsedMs;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Entry implements Serializable {
        private String name;
        /** {@code table}, {@code view}, {@code file}, {@code directory}, {@code database} (Hive metastore, ADR 0106). */
        private String kind;
        private Long size;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Column implements Serializable {
        private String name;
        private String type;
        private Boolean nullable;
    }
}
