package graal.systems.core.json;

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

import com.fasterxml.jackson.annotation.JsonProperty;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonSerialize;
import org.springframework.util.MimeType;

import java.time.Instant;

public abstract class BlobMetadataMixin {

    @JsonProperty("last_modified")
    private Instant lastModified;

    @JsonProperty("content_type")
    @JsonDeserialize(using = MimeTypeDeserializer.class)
    @JsonSerialize(using = MimeTypeSerializer.class)
    private MimeType contentType;

}
