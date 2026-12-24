// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import lombok.Data;

import java.time.Instant;

/**
 * An alert send, for the history of a job or a workflow ({@code s_system.notification_delivery},
 * 2026-10-19). One row per alert and per destination, retries included ({@code attempts}).
 * Never a header, body or URL query: {@code destination} is the URL without its query
 * (webhook), the host (Event Hub) or nothing (email).
 */
@Data
public class NotificationDelivery {

    public static final String DELIVERED = "delivered";
    public static final String FAILED = "failed";
    /** Destination refused before any send (internal network, unreadable URL): never retried. */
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
