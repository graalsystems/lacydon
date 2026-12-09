package graal.systems.common;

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
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

public class FreemarkerRendererTests {

    @Test
    public void test() throws JacksonException {

        FreemarkerRenderer freemarkerRenderer = new FreemarkerRenderer(Optional.of(new ObjectMapper()));
        Map<String, Object> metadata = Map.of("definition", new ObjectMapper().writeValueAsString(Map.of("key1", "value1")));
        Map<String, Object> root = Map.of("metadata", metadata);
        String s = freemarkerRenderer.renderFromString("""
                echo '${metadata['definition']}'
                """, root);

        System.err.println(s);

    }
}
