package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * A refused edge message: it is IGNORED (WARN log, counter), never replayed (§3). {@link #reason}
 * is a short and stable code, without message data.
 */
public class EdgeProtocolException extends RuntimeException {

    private final String reason;

    public EdgeProtocolException(String reason, String detail) {
        super(reason + (detail == null || detail.isEmpty() ? "" : ": " + detail));
        this.reason = reason;
    }

    public String reason() {
        return this.reason;
    }
}
