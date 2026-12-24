package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

/**
 * Microsoft Teams notification (lot L5, 2026-10-21): an incoming webhook (connector or Workflows). The URL
 * is a tenant SECRET — {@code secret} only carries its id; it is read at the time of
 * sending and appears neither in the contract, nor in the database on the job side, nor in a log.
 */
@Data
public class TeamsNotification implements Notification {
    /** The id of the tenant secret whose value is the URL of the incoming webhook. */
    private String secret;
    /** Card title (optional; default: the subject of the alert). */
    private String title;
}
