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
 * A refusal of rights that answers with the code and the status of the operation rather than 403 (a query the engine
 * or its plan refuses): in the action log it is a refusal all the same, which the code alone would not say.
 */
public class RefusedException extends InternalException {

    public RefusedException(Error error) {
        super(error);
    }
}
