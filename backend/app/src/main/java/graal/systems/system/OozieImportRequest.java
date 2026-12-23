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

import java.util.Map;

/**
 * {@code POST /projects/{project_id}/imports/oozie} (ADR 0105, lot H5): an Oozie application, as text. The jars
 * of {@code lib/} are expected as already uploaded libraries ({@code libraries}: file name → library
 * key); the scripts (HiveQL, shell) in {@code files} (name → content). Dry run by default.
 */
@Data
public class OozieImportRequest {
    private String workflowXml;
    private String coordinatorXml;
    private String bundleXml;
    /** {@code job.properties}: the values of the {@code ${…}}. */
    private Map<String, String> properties;
    private Map<String, String> files;
    private Map<String, String> libraries;
    /** Path rewriting by prefix ({@code hdfs://nn:8020/data} → {@code s3a://lac/hdfs/data}, H3 plan). */
    private Map<String, String> pathRewrites;
    /** Name prefix of the created jobs and workflow; absent: the name of the Oozie workflow. */
    private String namePrefix;
    /** The instance type of the created jobs (required to apply). */
    private String instanceType;
    /** The identity under which the jobs and the workflow run (required to apply). */
    private String identityId;
    /** Where the scheduled runs go when the import carries a coordinator (then required to apply, 2026-11-05). */
    private String infrastructureId;
    /** False: apply; absent or true: dry run, nothing is written. */
    private Boolean dryRun;
}
