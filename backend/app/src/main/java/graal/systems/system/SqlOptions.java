package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * A SQL job (F3.3, lot L05): a READ statement executed on a tenant warehouse by graal-api's SQL
 * façade (its classifier, its Trino plan guard), without a pod. The result goes:
 * <ul>
 *   <li>{@code output = "table"}: into an Iceberg table of the warehouse schema ({@code CREATE TABLE
 *       … AS}), the platform Trino only;</li>
 *   <li>{@code output = "file"} (default): into a CSV or JSON file (one line per record) in the
 *       tenant's data lake, under {@code path} (default {@code sql-results/<job>/<run>/}).</li>
 * </ul>
 */
@Data
@EqualsAndHashCode(callSuper = false)
public class SqlOptions extends Options {

    public static final String OUTPUT_FILE = "file";
    public static final String OUTPUT_TABLE = "table";
    public static final String MODE_CREATE = "create";
    public static final String MODE_REPLACE = "replace";
    public static final String FORMAT_CSV = "csv";
    public static final String FORMAT_JSON = "json";

    private String datawarehouseId;
    private String statement;
    private String output = OUTPUT_FILE;
    private String table;
    private String mode = MODE_CREATE;
    private String format = FORMAT_CSV;
    private String path;
    private Integer maxRows;
}
