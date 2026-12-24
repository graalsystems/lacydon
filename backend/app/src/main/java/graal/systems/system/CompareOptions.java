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

import java.util.List;

/**
 * The {@code compare} type (ADR 0105, lot H8): compares two datasets — the old one (the customer's Hive) and
 * the new one
 * (graal's Iceberg) during the double run — with a platform Spark script. Each side is
 * {@code graal:<namespace>.<table>} (tenant Iceberg catalog), {@code hive:<database>.<table>} (customer
 * metastore,
 * {@code metastore_connection_id}) or {@code parquet:}/{@code orc:}{@code s3a://<bucket>/<prefix>} (a project
 * bucket).
 * The verdict ({@code equal}) goes to the run results, readable by a {@code ConditionTask} of the workflow.
 */
@Data
public class CompareOptions extends Options {
    private String left;
    private String right;
    /** The key columns: with them, rows missing on one side and differing rows; without, multiset comparison. */
    private List<String> keys;
    /** The compared columns; absent: all those of both sides. */
    private List<String> columns;
    /** The tolerated relative difference on numeric sums (0 by default). */
    private Double tolerance;
    /** The differing rows reported (keys only), 20 by default, 100 at most. */
    private Integer sampleRows;
    /** True: a difference fails the run; false or absent: the run succeeds and the verdict is in its results. */
    private Boolean failOnDifference;
    /** The Hive metastore of a {@code hive:} side (H2). */
    private String metastoreConnectionId;
    /**
     * The HDFS where the files of the tables of a {@code hive:} side live ({@code hdfs} connection of the
     * project): its
     * namenode and datanodes are opened to the run, Kerberos included. Without it, a Hive table sitting on the
     * customer's
     * HDFS cannot be read (closed egress, measured on k3s on 2026-11-05).
     */
    private String hdfsConnectionId;
}
