package graal.systems.notification;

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

import java.io.Serializable;

/**
 * Who sent a notification through the API.
 *
 * @param type {@code user} or {@code client}, as role assignments write it
 * @param id   the identifier role assignments carry
 * @param name what a person reads: a user name, the name of a service identity, or the identifier
 */
public record Sender(String type, String id, String name) implements Serializable {
}
