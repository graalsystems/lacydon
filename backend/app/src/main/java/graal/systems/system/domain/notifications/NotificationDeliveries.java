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
 * {@code graal.notifications.deliveries{channel, event, outcome}} : l'issue de chaque alerte de run ou
 * de workflow. Le canal vient du TYPE de notification ({@code webhook}, {@code mail}, {@code eventhub}),
 * l'événement est {@code start}, {@code success}, {@code failure} ou {@code alert} (SLA) — jamais la destination ni le run.
 *
 * <p>Un processeur ne lève toujours rien (une alerte ratée ne fait pas échouer le run, et ses journaux
 * n'ont pas changé) : son envoi REND son issue, et c'est elle qui est comptée.</p>
 */
public final class NotificationDeliveries {

    public static final String SENT = "sent";
    public static final String FAILED = "failed";
    /** Le canal n'est pas servi ici : aucun processeur pour ce type, aucun SMTP, fonction coupée. */
    public static final String UNSUPPORTED = "unsupported";

    private final MeterRegistry registry;

    public NotificationDeliveries(MeterRegistry registry) {
        this.registry = registry == null ? GraalMeter.noop() : registry;
    }

    public void record(String channel, String event, String outcome) {
        GraalMeter.NOTIFICATIONS_DELIVERIES.counter(this.registry, channel, event, outcome).increment();
    }

    /** Le canal d'une notification : le nom de sa classe sans {@code Notification}, en minuscules. */
    public static String channel(Object notification) {
        if (notification == null) {
            return GraalMeter.UNKNOWN;
        }
        String simple = notification.getClass().getSimpleName();
        String name = simple.endsWith("Notification") ? simple.substring(0, simple.length() - "Notification".length()) : simple;
        return name.isEmpty() ? GraalMeter.UNKNOWN : name.toLowerCase(Locale.ROOT);
    }

    /**
     * L'événement d'une alerte déjà construite ({@code run.started}, {@code workflow_run.complete}, {@code sla.*}…) :
     * {@code start}, {@code success}, {@code failure}, {@code alert} (SLA) ; {@code unknown} sinon.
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

    /** L'issue d'une réponse HTTP du destinataire : envoyée sous 400, en échec au-delà. */
    public static String ofHttpStatus(int status) {
        return status >= 200 && status < 400 ? SENT : FAILED;
    }
}
