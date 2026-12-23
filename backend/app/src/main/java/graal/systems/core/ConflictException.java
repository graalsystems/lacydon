package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * The state of the resource opposes the request (lot L2, 2026-10-21): too many active runs for a workflow
 * ({@code workflow_concurrency}), run to replay not finished yet ({@code workflow_run_not_finished}).
 * {@code RefusalStatus} turns it into <strong>409</strong>, with the explicit error code: the request is
 * valid, it is the timing that is not.
 */
public class ConflictException extends InternalException {

    public ConflictException(Error error) {
        super(error);
    }
}
