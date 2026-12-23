package graal.systems.system.domain.notifications;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.metrics.GraalMeter;
import io.micrometer.core.instrument.MeterRegistry;

import java.util.Locale;

/**
 * {@code graal.notifications.deliveries{channel, event, outcome}}: the outcome of each run or
 * workflow alert. The channel comes from the notification TYPE ({@code webhook}, {@code mail}, {@code
 * eventhub}),
 * the event is {@code start}, {@code success}, {@code failure} or {@code alert} (SLA) — never the destination or
 * the run.
 *
 * <p>A processor still throws nothing (a missed alert does not make the run fail, and its logs
 * have not changed): its send RETURNS its outcome, and that is what is counted.</p>
 */
public final class NotificationDeliveries {

    public static final String SENT = "sent";
    public static final String FAILED = "failed";
    /** The channel is not served here: no processor for this type, no SMTP, feature disabled. */
    public static final String UNSUPPORTED = "unsupported";

    private final MeterRegistry registry;

    public NotificationDeliveries(MeterRegistry registry) {
        this.registry = registry == null ? GraalMeter.noop() : registry;
    }

    public void record(String channel, String event, String outcome) {
        GraalMeter.NOTIFICATIONS_DELIVERIES.counter(this.registry, channel, event, outcome).increment();
    }

    /** The channel of a notification: the name of its class without {@code Notification}, in lowercase. */
    public static String channel(Object notification) {
        if (notification == null) {
            return GraalMeter.UNKNOWN;
        }
        String simple = notification.getClass().getSimpleName();
        String name = simple.endsWith("Notification") ? simple.substring(0, simple.length() - "Notification".length()) : simple;
        return name.isEmpty() ? GraalMeter.UNKNOWN : name.toLowerCase(Locale.ROOT);
    }

    /**
     * The event of an already built alert ({@code run.started}, {@code workflow_run.complete}, {@code sla.*}…):
     * {@code start}, {@code success}, {@code failure}, {@code alert} (SLA); {@code unknown} otherwise.
     */
    public static String event(java.util.Map<String, Object> payload) {
        String e = payload == null || payload.get("event") == null ? "" : String.valueOf(payload.get("event"));
        if (e.endsWith(".started")) {
            return "start";
        }
        if (e.endsWith(".complete")) {
            return "success";
        }
        if (e.endsWith(".failed")) {
            return "failure";
        }
        return e.startsWith("sla.") ? "alert" : GraalMeter.UNKNOWN;
    }

    /** The outcome of an HTTP response from the recipient: sent below 400, failed beyond. */
    public static String ofHttpStatus(int status) {
        return status >= 200 && status < 400 ? SENT : FAILED;
    }
}
