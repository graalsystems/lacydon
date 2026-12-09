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

import graal.systems.core.BlobMetadata;
import lombok.Data;

@Data
public class File {
    private BlobMetadata metadata;
    private boolean directory;
    private String path;
    private String name;
}
