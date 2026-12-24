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
 * The {@code hdfs-copy} type (ADR 0105, lot H3): copy of the customer's HDFS directories to a project S3
 * bucket, by
 * {@code hadoop distcp} run locally in the {@code hadoop} image, then verification (files and bytes on each
 * side).
 * The {@code hdfs} connection gives the namenode (RPC) and, if kerberized, the run's ticket (H1); the bucket of
 * {@code target} gives its keys according to the rules of Hadoop runs ({@code HadoopS3Access}).
 */
@Data
public class HdfsCopyOptions extends Options {
    private String hdfsConnectionId;
    /** The copied HDFS directories (absolute), each to {@code <target>/<its name>}. */
    private List<String> sources;
    /** {@code s3a://<bucket>[/<prefix>]}: a project bucket that the job identity reads and writes. */
    private String target;
    /**
     * True: rewrites everything ({@code -overwrite}); false or absent: only copies what is missing or differs
     * ({@code -update}).
     */
    private Boolean overwrite;
    /** False: no verification after copy; absent: verification. */
    private Boolean verify;
    /** The number of parallel copies ({@code -m}); absent: the cores of the instance type. */
    private Integer maxMaps;
}
