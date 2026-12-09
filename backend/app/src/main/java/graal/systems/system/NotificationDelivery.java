// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import lombok.Data;

import java.time.Instant;

/**
 * Un envoi d'alerte, pour l'historique d'un job ou d'un workflow ({@code s_system.notification_delivery},
 * 2026-10-19). Une ligne par alerte et par destination, reprises comprises ({@code attempts}).
 * Jamais d'en-tête, de corps ni de requête d'URL : {@code destination} est l'URL sans sa requête
 * (webhook), l'hôte (Event Hub) ou rien (courriel).
 */
@Data
public class NotificationDelivery {

    public static final String DELIVERED = "delivered";
    public static final String FAILED = "failed";
    /** Destination refusée avant tout envoi (réseau interne, URL illisible) : jamais reprise. */
    public static final String BLOCKED = "blocked";

    private String id;
    private String sourceKind;
    private String sourceId;
    private String runId;
    private String notificationId;
    private String type;
    private String event;
    private String outcome;
    private Integer attempts;
    private Integer statusCode;
    private String error;
    private String destination;
    private Long durationMs;
    private Instant created;
}
