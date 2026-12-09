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
 * Du HiveQL (registre §0, type {@code hive}) exécuté par {@code spark-sql} en mode local, dans
 * l'image {@code spark} : sur le catalogue Iceberg du locataire (façade REST, ADR 0029) quand le run
 * en reçoit un jeton, sinon sur un catalogue Iceberg éphémère du run. Pas de metastore Thrift.
 */
@Getter
@Setter
public class HiveOptions extends Options {
    /** Le script HiveQL, une ligne par entrée. Requis. */
    private List<String> lines;
    /** {@code --conf} de Spark (mêmes règles que {@code SparkOptions.conf}). */
    private Map<String, String> conf;
    /** Spark DISTRIBUÉ (ADR 0047, ADR 0105 lot H7) : ≥ 2 = un cluster standalone du run ({@link SparkClusterSpec}) ; absent = local. */
    private Integer numberExecutors;
    /** Le type d'instance des workers (à défaut {@code instance_type}). */
    private String executorInstanceType;
}
