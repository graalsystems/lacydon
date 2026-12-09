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

@Data
public class ManagedS3Uri extends Uri {
    private String infrastructureId;
    private String endpoint;
    private String region;
    private Boolean pathStyleAccess;
    private String accessKey;
    private String secretKey;
    private long maxSize;
    private long maxObject;
}
