package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * Un message edge refusé : il est IGNORÉ (journal WARN, compteur), jamais rejoué (§3). {@link #reason}
 * est un code court et stable, sans donnée du message.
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
