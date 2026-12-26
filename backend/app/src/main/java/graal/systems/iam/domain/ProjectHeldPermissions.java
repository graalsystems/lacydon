package graal.systems.iam.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.security.rbac.Scope;

import java.util.List;
import java.util.Map;

import static graal.systems.security.rbac.CommonActions.*;

/**
 * For each type a project contains, the permissions on a resource that its checks also accept from somewhere else
 * than the resource itself: what {@code GET /permissions} adds when callers ask about themselves (ADR 0131).
 *
 * <p>A list, never the project's own patterns: {@code /*} held on a project would promise {@code /job/grant},
 * which the checks refuse, because sharing looks at the resource alone. Each line mirrors a check of the
 * manager of that type; a check that starts or stops accepting the project changes its line here.</p>
 */
final class ProjectHeldPermissions {

    /**
     * {@code told} is answered for the resource when {@code held} is granted on the project, or on the resource
     * itself when {@code onProject} is false.
     */
    record Accepted(String told, String held, boolean onProject) {

        Scope check(String resourceType, String resourceId, String projectId) {
            return onProject ? Scope.of(PROJECT, projectId, held) : Scope.of(resourceType, resourceId, held);
        }
    }

    private static final Map<String, List<Accepted>> BY_TYPE = Map.of(
            JOB, List.of(
                    // A job is read by id with the right to read its project; lists ask for /job/read.
                    from(JOB_READ, PROJECT_READ),
                    same(JOB_READ),
                    same(JOB_EDIT),
                    same(JOB_DELETE),
                    same(RUN_CREATE),
                    same(RUN_READ),
                    same(RUN_DELETE),
                    // updateRun takes /run/cancel for a cancellation alone, and /job/edit on the job or /job/delete on
                    // the project for any change.
                    same(RUN_CANCEL),
                    from(RUN_CANCEL, JOB_DELETE),
                    new Accepted(RUN_CANCEL, JOB_EDIT, false)),
            WORKFLOW, List.of(
                    same(WORKFLOW_READ),
                    same(WORKFLOW_EDIT),
                    same(WORKFLOW_DELETE),
                    same(RUN_CREATE),
                    same(RUN_READ),
                    same(RUN_DELETE),
                    same(RUN_CANCEL),
                    from(RUN_CANCEL, WORKFLOW_DELETE),
                    new Accepted(RUN_CANCEL, WORKFLOW_EDIT, false)),
            EXPERIMENT, List.of(same(EXPERIMENT_READ), same(EXPERIMENT_EDIT), same(EXPERIMENT_DELETE)),
            ENDPOINT, List.of(same(ENDPOINT_READ), same(ENDPOINT_EDIT), same(ENDPOINT_DELETE)),
            // Deleting a workspace looks at the workspace alone.
            WORKSPACE, List.of(from(WORKSPACE_READ, PROJECT_READ), from(WORKSPACE_EDIT, PROJECT_EDIT)));

    private ProjectHeldPermissions() {
    }

    static List<Accepted> of(String resourceType) {
        return BY_TYPE.getOrDefault(resourceType, List.of());
    }

    private static Accepted same(String permission) {
        return new Accepted(permission, permission, true);
    }

    private static Accepted from(String told, String held) {
        return new Accepted(told, held, true);
    }
}
