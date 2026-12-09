package graal.systems.meta;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;

/** Un nom de terme de glossaire déjà pris dans le locataire : 409 {@code GLOSSARY_TERM_ALREADY_EXISTS}. */
public class GlossaryTermConflictException extends InternalException {

    public GlossaryTermConflictException(String name) {
        super(StandardErrorCodes.GLOSSARY_TERM_ALREADY_EXISTS.getError(name));
    }
}
