// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import java.time.Instant;

/**
 * An event seen by a trigger (2026-10-10): the row of {@code s_system.run_trigger_event}.
 * Statuses: {@value #FIRED} (a run was launched, {@code runId}), {@value #FAILED} (the launch
 * failed, {@code detail}), {@value #BASELINE} (object present when the sensor was created: seen, never
 * launched). A row whose key starts with {@value #SENSOR_PREFIX} is not an event: it says why the file sensor
 * of the trigger currently fails or reads only part of the files.
 */
public record TriggerEvent(String triggerId, String eventKey, String tenantId, String status, String runId,
                           String detail, Instant created) {

    public static final String FIRED = "fired";
    public static final String FAILED = "failed";
    public static final String BASELINE = "baseline";
    public static final String PENDING = "pending";
    /** Returned (never written) when the event was already known: nothing was rerun. */
    public static final String DUPLICATE = "duplicate";
    public static final String SENSOR_PREFIX = "sensor:";
}
