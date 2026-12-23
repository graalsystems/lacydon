package graal.systems.meta;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;

/** A glossary term name already taken in the tenant: 409 {@code GLOSSARY_TERM_ALREADY_EXISTS}. */
public class GlossaryTermConflictException extends InternalException {

    public GlossaryTermConflictException(String name) {
        super(StandardErrorCodes.GLOSSARY_TERM_ALREADY_EXISTS.getError(name));
    }
}
