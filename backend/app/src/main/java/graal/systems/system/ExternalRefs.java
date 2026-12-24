package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Optional;

/**
 * The <strong>external reference</strong> of a run: a FREE string, set by the caller at launch
 * ({@code external_ref} of {@code POST /jobs/{jobId}/runs}) to find their run again (identifier of their
 * request, of a
 * work item…). The platform does not interpret it: it stores it, returns it with the run, filters on it
 * ({@code ?external_ref=}) and writes it into the audit line of the creation. Never modified afterwards.
 *
 * <p>Bounded to {@value #MAX_LENGTH} characters, without control characters (a line break in a log or a
 * CSV distorts the reading); space is allowed, the empty string is not. It is NOT a secret: it is
 * readable by any reader of the run and of the audit log.</p>
 */
public final class ExternalRefs {

    public static final int MAX_LENGTH = 256;

    private ExternalRefs() {
    }

    /** The reference if it is valid, otherwise 400 {@code EXTERNAL_REF_INVALID}. {@code null} stays {@code null}. */
    public static String check(String value) {
        if (value == null) {
            return null;
        }
        String problem = problem(value);
        if (problem != null) {
            throw StandardErrorCodes.EXTERNAL_REF_INVALID.wrapAsException(problem);
        }
        return value;
    }

    /** The {@code ?external_ref=} filter: absent or empty = no filter; otherwise the same rules as on write. */
    public static Optional<String> filter(Optional<String> queryParam) {
        return queryParam.filter(v -> !v.isEmpty()).map(ExternalRefs::check);
    }

    static String problem(String value) {
        if (value.isBlank()) {
            return "it must not be blank";
        }
        if (value.codePointCount(0, value.length()) > MAX_LENGTH) {
            return "it is limited to " + MAX_LENGTH + " characters";
        }
        if (value.codePoints().anyMatch(Character::isISOControl)) {
            return "it must not contain control characters";
        }
        return null;
    }
}
