package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Error;

/**
 * A resource of the social area not found IN THE TENANT of the caller (activity, comment,
 * reaction, follow, or the followed resource itself): the handler returns it as a 404 with its
 * explicit {@link Error}. Distinct from an {@code InternalException}, which the common handler returns as
 * 400.
 */
public class SocialNotFoundException extends RuntimeException {

    private final transient Error error;

    public SocialNotFoundException(Error error) {
        super(error.getMessage());
        this.error = error;
    }

    public Error getError() {
        return this.error;
    }
}
