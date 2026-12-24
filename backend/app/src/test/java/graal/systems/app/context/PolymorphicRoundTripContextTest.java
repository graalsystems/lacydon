package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AssignableTypeFilter;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A JSON round trip keeps the polymorphic type (2026-10-03). A PATCH serializes the object, applies the
 * patch, then reads it back ({@code JsonUtils.applyPatch}): if the round trip loses the discriminator, EVERY
 * PATCH of this type comes out as a 500. Measured on external warehouses: {@code ExternalDataWarehouseOptions}
 * declared a {@code type} field with the same name as the discriminator, written after it as null (and the
 * json-patch tree keeps the last key). For each polymorphic
 * base of the application (its mixin, or itself, carries {@code @JsonTypeInfo}), each instantiable concrete
 * subtype does the round trip with the APPLICATION mapper and must come back with the same type.
 */
class PolymorphicRoundTripContextTest extends FullContextTest {

    @Test
    @DisplayName("each polymorphic subtype comes back with the same type after a JSON round trip")
    void everySubtypeSurvivesARoundTrip() throws Exception {
        ObjectMapper mapper = this.context.getBean(ObjectMapper.class);
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false) {
            @Override
            protected boolean isCandidateComponent(org.springframework.beans.factory.annotation.AnnotatedBeanDefinition definition) {
                return true;
            }
        };
        scanner.addIncludeFilter((reader, factory) -> true);
        List<Class<?>> all = new ArrayList<>();
        for (BeanDefinition definition : scanner.findCandidateComponents("graal.systems")) {
            try {
                Class<?> c = Class.forName(definition.getBeanClassName(), false, getClass().getClassLoader());
                java.security.CodeSource source = c.getProtectionDomain().getCodeSource();
                if (source != null && source.getLocation().toString().contains("test-classes")) {
                    continue; // the test classes (doubles) are not the application
                }
                all.add(c);
            } catch (Throwable ignored) {
                // class not loadable in this context (optional dependency): not measured
            }
        }
        Map<Class<?>, String> bases = new LinkedHashMap<>();
        for (Class<?> c : all) {
            Class<?> mixin = mapper.serializationConfig().findMixInClassFor(c);
            JsonTypeInfo info = mixin != null ? mixin.getAnnotation(JsonTypeInfo.class) : null;
            if (info == null) {
                info = c.getAnnotation(JsonTypeInfo.class);
            }
            if (info != null && info.include() == JsonTypeInfo.As.PROPERTY) {
                bases.put(c, info.property());
            }
        }
        List<String> broken = new ArrayList<>();
        List<String> unnamed = new ArrayList<>();
        int measured = 0;
        for (Map.Entry<Class<?>, String> base : bases.entrySet()) {
            for (Class<?> c : all) {
                if (!base.getKey().isAssignableFrom(c) || c.isInterface() || Modifier.isAbstract(c.getModifiers())) {
                    continue;
                }
                // Without a registered type name (@JsonTypeName on the class or its mixin), the subtype cannot
                // be created from JSON: no PATCH reaches it. Listed, not measured.
                Class<?> ownMixin = mapper.serializationConfig().findMixInClassFor(c);
                boolean named = c.isAnnotationPresent(com.fasterxml.jackson.annotation.JsonTypeName.class)
                        || (ownMixin != null && ownMixin.isAnnotationPresent(com.fasterxml.jackson.annotation.JsonTypeName.class));
                if (!named) {
                    unnamed.add(c.getSimpleName());
                    continue;
                }
                Object instance;
                try {
                    instance = c.getDeclaredConstructor().newInstance();
                } catch (ReflectiveOperationException e) {
                    continue;
                }
                measured++;
                String json = mapper.writerFor(base.getKey()).writeValueAsString(instance);
                try {
                    // THE path of a PATCH, an empty patch: serialization by the application mapper,
                    // Jackson 2 tree of json-patch (which keeps the LAST duplicate key), reread. A
                    // direct readValue (Jackson 3 keeps the first discriminator) let the defect through.
                    @SuppressWarnings("unchecked")
                    Object back = graal.systems.rest.JsonUtils.applyPatch(mapper,
                            new com.github.fge.jsonpatch.JsonPatch(java.util.List.of()), instance, (Class<Object>) base.getKey());
                    if (back == null || back.getClass() != c) {
                        broken.add(c.getSimpleName() + " (" + base.getKey().getSimpleName() + ") → " + (back == null ? "null" : back.getClass().getSimpleName()));
                    }
                } catch (Exception e) {
                    broken.add(c.getSimpleName() + " (" + base.getKey().getSimpleName() + "): " + e.getClass().getSimpleName() + " sur " + json);
                }
            }
        }
        assertThat(bases).as("polymorphic bases found (a guard that finds nothing would be green)").hasSizeGreaterThan(5);
        assertThat(measured).as("subtypes measured").isGreaterThan(20);
        System.out.println("PolymorphicRoundTripContextTest: " + measured + " subtypes measured, without a type name (not reachable): " + unnamed);
        assertThat(broken).as("subtypes that lose their type on the round trip (every PATCH in 500)").isEmpty();
    }
}
