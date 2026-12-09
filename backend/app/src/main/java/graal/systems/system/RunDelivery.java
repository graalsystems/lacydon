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
 * L'état de livraison de la commande d'un run sur un device en mode {@code agent} (ADR 0085, lot E4),
 * en LECTURE seule : lu dans {@code s_system.device_message} avec le run, jamais écrit par l'API.
 *
 * @param state  {@code queued}, {@code published}, {@code accepted}, {@code rejected}, {@code expired},
 *               {@code withdrawn}
 * @param at     le dernier changement d'état (acquittement, publication, sinon dernière écriture)
 * @param reason la raison, {@code CODE: détail}, posée par l'agent ({@code POLICY_REGISTRY_DENIED}, {@code SPEC_INVALID}…) ou la plateforme ({@code RUN_EXPIRED}, {@code RUN_KILLED})
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RunDelivery implements Serializable {

    private String state;
    private Instant at;
    private String reason;

    /** L'état d'une ligne de {@code device_message} tel que l'API le rend ({@code sent} → {@code published}). */
    public static String state(String messageState) {
        if (messageState == null) {
            return null;
        }
        return switch (messageState) {
            case "sent" -> "published";
            // Le device connaissait déjà ce run : il l'a accepté (protocole v1 §4.1).
            case "duplicate" -> "accepted";
            default -> messageState;
        };
    }
}
