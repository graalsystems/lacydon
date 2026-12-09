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
 * Un aller-retour JSON garde le type polymorphe (2026-10-03). Un PATCH sérialise l'objet, applique le
 * patch, puis le relit ({@code JsonUtils.applyPatch}) : si l'aller-retour perd le discriminant, TOUT
 * PATCH de ce type sort en 500. Mesuré sur les entrepôts externes : {@code ExternalDataWarehouseOptions}
 * déclarait un champ {@code type} homonyme du discriminant, écrit après lui à null (et l'arbre de json-patch
 * garde la dernière clé). Pour chaque base
 * polymorphe de l'application (son mixin, ou elle-même, porte {@code @JsonTypeInfo}), chaque sous-type
 * concret instanciable fait l'aller-retour avec le mapper de l'APPLICATION et doit revenir du même type.
 */
class PolymorphicRoundTripContextTest extends FullContextTest {

    @Test
    @DisplayName("chaque sous-type polymorphe revient du même type après un aller-retour JSON")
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
                    continue; // les classes de test (doublures) ne sont pas l'application
                }
                all.add(c);
            } catch (Throwable ignored) {
                // classe non chargeable dans ce contexte (dépendance optionnelle) : hors mesure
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
                // Sans nom de type enregistré (@JsonTypeName sur la classe ou son mixin), le sous-type ne
                // se crée pas depuis du JSON : aucun PATCH ne l'atteint. Listé, pas mesuré.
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
                    // LE chemin d'un PATCH, un patch vide : sérialisation par le mapper de l'application,
                    // arbre Jackson 2 de json-patch (qui garde la DERNIÈRE clé en double), relecture. Un
                    // readValue direct (Jackson 3 garde le premier discriminant) laissait passer le défaut.
                    @SuppressWarnings("unchecked")
                    Object back = graal.systems.rest.JsonUtils.applyPatch(mapper,
                            new com.github.fge.jsonpatch.JsonPatch(java.util.List.of()), instance, (Class<Object>) base.getKey());
                    if (back == null || back.getClass() != c) {
                        broken.add(c.getSimpleName() + " (" + base.getKey().getSimpleName() + ") → " + (back == null ? "null" : back.getClass().getSimpleName()));
                    }
                } catch (Exception e) {
                    broken.add(c.getSimpleName() + " (" + base.getKey().getSimpleName() + ") : " + e.getClass().getSimpleName() + " sur " + json);
                }
            }
        }
        assertThat(bases).as("bases polymorphes trouvées (un garde qui ne trouve rien serait vert)").hasSizeGreaterThan(5);
        assertThat(measured).as("sous-types mesurés").isGreaterThan(20);
        System.out.println("PolymorphicRoundTripContextTest : " + measured + " sous-types mesurés, sans nom de type (non atteignables) : " + unnamed);
        assertThat(broken).as("sous-types qui perdent leur type à l'aller-retour (tout PATCH en 500)").isEmpty();
    }
}
