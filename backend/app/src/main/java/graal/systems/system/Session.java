package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

import java.time.Instant;

/**
 * An interactive SESSION (ADR 0042 §5): a live Jupyter kernel, carried by a workspace of
 * type {@code kernel} (Deployment, Service and NetworkPolicy of ADR 0028), to which graal-api relays
 * cell execution ({@code POST /sessions/{id}}). Replaces the "live coding" sessions of the
 * low-code engine on a permanent Zeppelin (legacy), removed along with them.
 */
@Data
public class Session {
    private String id;
    private String tenantId;
    /** The {@code kernel} workspace that carries the kernel: its permissions are those of the session. */
    private String workspaceId;
    private String projectId;
    private String name;
    /** The kernel ({@code python3}). */
    private String kernel;
    private String owner;
    /** The state of the workspace: {@code starting}, {@code running}, {@code stopped}… (read on demand). */
    private String status;
    /** In the legacy contract: the internal address of the kernel is NEVER returned (empty). */
    private String address = "";
    /** In the legacy contract (Zeppelin): not applicable, empty. */
    private String notebookId = "";
    private Instant created;
    private Instant lastTimeUsed;
}
