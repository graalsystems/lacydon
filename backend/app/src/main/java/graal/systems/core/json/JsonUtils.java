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

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import org.apache.commons.lang3.StringUtils;

public abstract class JsonUtils {

    public static <T> T parseJson(ObjectMapper objectMapper, String content, TypeReference<T> type) {
        try {
            return StringUtils.isBlank(content) ? null : objectMapper.readValue(content, type);
        } catch (JacksonException e) {
            throw new RuntimeException(e);
        }
    }

    public static <T> String toJson(ObjectMapper objectMapper, T content, TypeReference<T> type) {
        try {
            return content == null ? null : objectMapper.writerFor(type).writeValueAsString(content);
        } catch (JacksonException e) {
            throw new RuntimeException(e);
        }
    }
}
