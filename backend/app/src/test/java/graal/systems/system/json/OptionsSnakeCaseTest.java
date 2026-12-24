package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.Options;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AssignableTypeFilter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every field of a job's options comes out in snake_case, as in the contract. The mixins name their fields one by
 * one ({@code @JsonProperty}): a field added to the class without its mixin line came out in camelCase and, on
 * input, the contract's key was silently IGNORED (measured on 2026-11-05: {@code hdfs_connection_id} of
 * {@code compare}).
 */
class OptionsSnakeCaseTest {

    private static ObjectMapper mapper() {
        JsonMapper.Builder builder = JsonMapper.builder();
        CoreJacksonConfigurer.configure(builder);
        return builder.build();
    }

    @Test
    @DisplayName("every concrete subclass of Options serializes only snake_case keys")
    void everyOptionsKeyIsSnakeCase() throws Exception {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AssignableTypeFilter(Options.class));
        ObjectMapper mapper = mapper();
        List<String> offenders = new ArrayList<>();
        int checked = 0;
        for (BeanDefinition definition : scanner.findCandidateComponents("graal.systems")) {
            Class<?> type = Class.forName(definition.getBeanClassName());
            if (Modifier.isAbstract(type.getModifiers()) || type.getDeclaredConstructors().length == 0) {
                continue;
            }
            Object options;
            try {
                options = type.getDeclaredConstructor().newInstance();
            } catch (ReflectiveOperationException e) {
                continue;
            }
            JsonNode json = mapper.valueToTree(options);
            checked++;
            for (Map.Entry<String, JsonNode> field : json.properties()) {
                if (!field.getKey().matches("[a-z0-9_]+")) {
                    offenders.add(type.getSimpleName() + "." + field.getKey());
                }
            }
        }
        assertThat(checked).isGreaterThan(20);
        assertThat(offenders).as("keys not in snake_case (missing mixin line?)").isEmpty();
    }
}
