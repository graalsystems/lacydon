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
 * The options of a runtime image BUILD job (type {@code runtime}). This path is
 * <strong>cut off</strong> in v1 (debt 53 of {@code backend/CLAUDE.md}, settled on 2026-10-03): it
 * ran in {@code graal-run} a {@code ubuntu:xenial} init container and the
 * {@code gcr.io/kaniko-project/executor:debug} executor, two images from outside the platform registry,
 * with the tenant's registry credentials on the command line. The class remains in order to read
 * the contract and the jobs already stored; any creation, update or execution of such a job, and
 * any runtime build, answers <strong>501 {@code feature_disabled}</strong>
 * ({@value #BUILD_FEATURE}).
 */
@Data
public class RuntimeOptions extends Options {

    /** The feature named by the 501 response of a runtime build. */
    public static final String BUILD_FEATURE = "runtime-build";

    private String script;
    private String dockerfile;
    private String technicalName;
}
