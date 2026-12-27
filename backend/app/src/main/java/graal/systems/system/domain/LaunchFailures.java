// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalException;
import org.apache.commons.lang3.StringUtils;

/**
 * What a user reads of a run that could not be launched: the message of an error the platform wrote. Any other one may
 * carry an internal address or a piece of SQL: it stays in the log, which the caller writes.
 */
public final class LaunchFailures {

    /** A refusal the platform words itself, where the API has no error code for it. */
    public static final class Refusal extends IllegalStateException {
        public Refusal(String message) {
            super(message);
        }
    }

    private LaunchFailures() {
    }

    public static String message(Throwable error) {
        if (error instanceof InternalException || error instanceof FeatureDisabledException || error instanceof Refusal) {
            return StringUtils.abbreviate(error.getMessage(), 500);
        }
        return "The launch failed for a reason internal to the platform";
    }
}
