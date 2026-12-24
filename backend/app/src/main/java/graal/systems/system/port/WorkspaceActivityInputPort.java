package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Mono;

/**
 * The activity of a workspace (debt 58): the relay reports it on every relayed request or
 * frame; idle shutdown reads it.
 */
public interface WorkspaceActivityInputPort {

    /**
     * Reports an activity on the workspace. Writes at most once per window and per workspace (per
     * replica); empty without writing anything otherwise. The caller does not wait: a lost trace delays
     * the shutdown at worst, it never stops an active workspace wrongly more than one window too early.
     */
    Mono<Void> touch(String tenantId, String workspaceId);

    /** No trace (relay built without tracking, tests). */
    WorkspaceActivityInputPort NONE = (tenantId, workspaceId) -> Mono.empty();
}
