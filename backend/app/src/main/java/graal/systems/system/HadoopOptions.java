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

import lombok.Data;

/**
 * The options of a "raw" {@code hadoop} job (legacy): an external client uploaded {@code job.xml} into
 * the staging of the tenant's datalake, the {@code fetch-job-xml} init container fetched it. This type is
 * <strong>off</strong> (2026-11-03, workstream 7c, {@code docs/handoff/preuve-hadoop-staging-sts.md}): never
 * used, {@code amazon/aws-cli} init image outside Harbor (refused by Kyverno AFTER the STS call), an old
 * client's
 * {@code graal.systems/x-hadoop-job-id} label required. The YARN bridge and {@code apachehadoop} /
 * {@code apachemapreduce} cover the need. The class remains to read the contract and already stored jobs;
 * any creation, update, launch or execution answers <strong>501 {@code feature_disabled}</strong>
 * ({@value #FEATURE}), before any credential.
 */
@Data
public class HadoopOptions extends Options {

    /** The feature named by the 501 response of a raw {@code hadoop} job. */
    public static final String FEATURE = "job-type/hadoop";

    private String applicationType;
    private String applicationId;
    private String jobId;
    private String command;
    private String containerInstanceType;
}
