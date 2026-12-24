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
 * A POLICY refusal: the caller is authenticated and their request is valid, but the policy that governs them
 * (compute guardrails of an agent policy, 2026-12-05) forbids it. {@code RefusalStatus} turns it into
 * <strong>403</strong> with the explicit error code ({@code AGENT_*}), which says which bound is at stake.
 * Distinct from {@code UNAUTHORIZED} (missing RBAC permission): it is not a permission one can get granted by
 * changing role, it is a bound that only the policy administrator raises.
 */
public class ForbiddenException extends InternalException {

    public ForbiddenException(Error error) {
        super(error);
    }
}
