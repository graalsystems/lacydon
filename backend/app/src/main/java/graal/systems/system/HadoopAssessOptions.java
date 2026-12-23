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
 * The {@code hadoop-assess} type (ADR 0105, lot H6): a PLATFORM run ({@code hadoop-assess} image) that reads
 * the customer's Hadoop estate through the project connections, without ever writing to it, and prints its
 * assessment
 * ({@code GRAAL_RUN_REPORT}, {@code GRAAL_RUN_RESULTS}). Each source is optional; one is required.
 *
 * <ul>
 *   <li>ResourceManager, JobHistory, Oozie, Ranger: an {@code http} connection without authentication, or
 *       Kerberos (SPNEGO) with the run's ticket — the principal of a cited kerberized {@code hdfs}
 *       connection;</li>
 *   <li>WebHDFS: an {@code hdfs} connection ({@code hdfs_paths}: the directories to measure).</li>
 * </ul>
 */
@Data
public class HadoopAssessOptions extends Options {
    private String resourceManagerConnectionId;
    private String jobHistoryConnectionId;
    private String oozieConnectionId;
    private String rangerConnectionId;
    private String hdfsConnectionId;
    /** The measured HDFS directories (absolute); absent: {@code /}. */
    private List<String> hdfsPaths;
    /** The window of YARN applications read, in days (30 by default). */
    private Integer windowDays;
    /** The maximum number of applications (and Oozie executions) read per source (1,000 by default). */
    private Integer maxApplications;
}
