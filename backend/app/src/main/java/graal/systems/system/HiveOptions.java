package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Getter;
import lombok.Setter;

import java.util.List;
import java.util.Map;

/**
 * HiveQL (registry §0, {@code hive} type) executed by {@code spark-sql} in local mode, in
 * the {@code spark} image: on the tenant's Iceberg catalog (REST facade, ADR 0029) when the run
 * receives a token for it, otherwise on an ephemeral Iceberg catalog of the run. No Thrift metastore.
 */
@Getter
@Setter
public class HiveOptions extends Options {
    /** The HiveQL script, one line per entry. Required. */
    private List<String> lines;
    /** Spark {@code --conf} (same rules as {@code SparkOptions.conf}). */
    private Map<String, String> conf;
    /**
     * DISTRIBUTED Spark (ADR 0047, ADR 0105 lot H7): ≥ 2 = a standalone cluster of the run ({@link SparkClusterSpec});
     * absent = local.
     */
    private Integer numberExecutors;
    /** The instance type of the workers (failing that {@code instance_type}). */
    private String executorInstanceType;
}
