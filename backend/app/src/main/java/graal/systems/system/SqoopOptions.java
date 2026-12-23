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

/**
 * A "Sqoop" import or export (registry §0, type {@code apachesqoop}): graal's Sqoop FAÇADE
 * (ADR 0045) — the common tools and options of Sqoop 1.4.7, executed by Spark JDBC in local mode in
 * the {@code spark} image; JDBC to an S3 ({@code s3a://}) or local directory, or an Iceberg table of the
 * tenant's catalog ({@code --hive-import --hive-table}). The original Sqoop 1.4.7 does not run on
 * Hadoop 3.4.
 *
 * <p>{@code command} is the Sqoop line WITHOUT the word {@code sqoop} ({@code import --connect … --table
 * …}), split by {@link SqoopCommand} into inert words. A clear-text password ({@code --password}) is
 * refused: {@code passwordEnv} names the job secret that carries it, written to a file of the run and passed
 * with {@code --password-file}.</p>
 */
@Getter
@Setter
public class SqoopOptions extends Options {
    private String command;
    private String passwordEnv;
    /**
     * A data connection of the project (ADR 0071) that provides {@code --connect}, {@code --username} and the
     * password (its secret, under the rules of low-code secrets) — "turnkey" Sqoop. Excludes {@code --connect},
     * {@code --username} and {@code passwordEnv}.
     */
    private String connectionId;
    /**
     * DISTRIBUTED Spark (ADR 0047, ADR 0105 lot H7): ≥ 2 = a standalone cluster of the run ({@link SparkClusterSpec});
     * absent = local.
     */
    private Integer numberExecutors;
    /** The instance type of the workers (failing that {@code instance_type}). */
    private String executorInstanceType;
}
