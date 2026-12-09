package graal.systems.core;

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

import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class Credentials {
    private String type;
    private String identityId;
    private String secret;
}
