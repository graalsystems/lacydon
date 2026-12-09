package graal.systems.system.code.remote;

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

import graal.systems.core.Metadata;
import org.mapstruct.Mapper;
import org.mapstruct.factory.Mappers;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;

@Mapper
public interface Converter {

    Converter MAPPER = Mappers.getMapper(Converter.class);

    default OffsetDateTime map(Instant instant) {
        return instant != null ? instant.atOffset(ZoneOffset.UTC) : null;
    }

    default Instant map(OffsetDateTime offsetDateTime) {
        return offsetDateTime != null ? offsetDateTime.toInstant() : null;
    }

    default Metadata map(Map<String, Object> metadata) {
        if (metadata == null) {
            return null;
        }

        Metadata metadata1 = new Metadata();
        metadata1.any().putAll(metadata);
        return metadata1;
    }

    default Map<String, Object> map(Metadata metadata) {
        if (metadata == null) {
            return null;
        }

        return metadata.any();
    }
}
