package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.time.Instant;

/**
 * The delivery state of a run's command on a device in {@code agent} mode (ADR 0085, lot E4),
 * READ-only: read from {@code s_system.device_message} with the run, never written by the API.
 *
 * @param state  {@code queued}, {@code published}, {@code accepted}, {@code rejected}, {@code expired},
 *               {@code withdrawn}
 * @param at     the last state change (acknowledgment, publication, otherwise last write)
 * @param reason the reason, {@code CODE: detail}, set by the agent ({@code POLICY_REGISTRY_DENIED},
 *               {@code SPEC_INVALID}…) or the platform ({@code RUN_EXPIRED}, {@code RUN_KILLED})
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RunDelivery implements Serializable {

    private String state;
    private Instant at;
    private String reason;

    /** The state of a {@code device_message} row as the API returns it ({@code sent} → {@code published}). */
    public static String state(String messageState) {
        if (messageState == null) {
            return null;
        }
        return switch (messageState) {
            case "sent" -> "published";
            // The device already knew this run: it accepted it (protocol v1 §4.1).
            case "duplicate" -> "accepted";
            default -> messageState;
        };
    }
}
