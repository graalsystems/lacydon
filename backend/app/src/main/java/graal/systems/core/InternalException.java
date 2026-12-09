package graal.systems.core;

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

import lombok.Getter;

@Getter
public class InternalException extends RuntimeException {
    private final Error error;

    public InternalException(Error error) {
        super(error.toString());
        this.error = error;
    }
}
