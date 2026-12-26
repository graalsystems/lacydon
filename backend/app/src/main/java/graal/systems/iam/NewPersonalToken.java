/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

package graal.systems.iam;

import java.util.List;

/** The body of the creation of a personal token; {@code days} absent: the default lifetime. */
public record NewPersonalToken(String name, List<String> scopes, Integer days) {
}
