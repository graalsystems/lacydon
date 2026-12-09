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

import lombok.Data;
import org.springframework.util.MimeType;

import java.time.Instant;

@Data
public class BlobMetadata {
    private String key;
    private String filename;
    private Long size;
    private Instant lastModified;
    private MimeType contentType;
}
