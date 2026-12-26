// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import lombok.Data;

import java.time.Instant;
import java.util.List;

/**
 * An event trigger (2026-10-10, registry F3.11, ADR 0046): it launches a run of its TARGET
 * (a job or a workflow of its project) when an event arrives.
 *
 * <ul>
 *   <li>{@value #RUN_COMPLETED}: the end of a run of a SOURCE ({@code sourceKind} job or workflow,
 *   {@code sourceId}), in one of the {@code statuses} (default: {@code complete});</li>
 *   <li>{@value #OBJECT_CREATED}: the arrival of an object under {@code prefix} in a tenant bucket
 *   ({@code sourceKind} = bucket, {@code sourceId}) — sensor polled by the leader replica; the
 *   objects present when the trigger is created launch nothing;</li>
 *   <li>{@value #WEBHOOK}: a {@code POST /triggers/{id}/hooks} call signed with HMAC-SHA256 by the
 *   trigger's secret, returned ONCE at creation (or rotation), sealed in the database.</li>
 * </ul>
 * One event launches only one run (memory {@code s_system.run_trigger_event}); the run receives
 * {@code GRAAL_TRIGGER} and {@code GRAAL_TRIGGER_EVENT}.
 */
@Data
public class Trigger {

    public static final String RUN_COMPLETED = "run_completed";
    public static final String OBJECT_CREATED = "object_created";
    public static final String WEBHOOK = "webhook";
    public static final List<String> TYPES = List.of(RUN_COMPLETED, OBJECT_CREATED, WEBHOOK);
    public static final String BUCKET = "bucket";

    private String id;
    private String projectId;
    private String name;
    private String description;
    private Boolean enabled = Boolean.TRUE;
    private String type;
    /** {@code job} ou {@code workflow}. */
    private String targetKind;
    private String targetId;
    private String infrastructureId;
    private String deviceId;
    /** {@code job}, {@code workflow} (run_completed) ou {@code bucket} (object_created). */
    private String sourceKind;
    private String sourceId;
    private List<String> statuses;
    private String prefix;
    /** The CLEAR-TEXT secret of a webhook: only in the creation and rotation responses. */
    private String secret;
    /** The PUBLIC URL of the webhook ({@code graal.system.triggers.public-url} + path), returned, never written. */
    private String hookUrl;
    private boolean baselined;
    /** The baseline read the whole listing: false on a baseline of the first page only (before 2026-12-26). */
    private boolean baselinedAll;
    private String owner;
    private Instant created;
    private Instant updated;
    private Instant lastFiredAt;
}
