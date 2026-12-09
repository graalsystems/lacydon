package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.ImageRegistryAllowlist;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.HashMap;
import java.util.Map;

/**
 * La table d'images des tests (DP-1, 2026-11-12). Elle vivait dans le code principal
 * ({@code RuntimeImageResolver.DEFAULTS}) et servait de défaut à tout adaptateur construit à la main ;
 * le code n'a plus d'image par défaut, les tests posent donc la leur, explicitement. Mêmes références
 * qu'avant : les gabarits dorés ({@code golden/}) restent inchangés. Idem pour les registres admis d'un
 * {@code docker_image} explicite ({@code graal.runtime.allowed-registries}), vides par défaut dans le code.
 */
public final class TestRuntimeImages {

    public static final Map<String, String> DEFAULTS = Map.of(
            RuntimeImageResolver.PYTHON, "registry.example.com/graal-runtime/python:3.11",
            RuntimeImageResolver.SPARK, "registry.example.com/graal-runtime/spark-py:3.5.9",
            RuntimeImageResolver.BASH, "registry.example.com/graal-runtime/toolbox:3.21",
            RuntimeImageResolver.TOOLBOX, "registry.example.com/graal-runtime/toolbox:3.21"
    );

    /** Le registre admis des tests : celui de l'exploitant dont les gabarits dorés portent les images. */
    public static final String ALLOWED_REGISTRIES = "registry.example.com/";

    private TestRuntimeImages() {
    }

    public static RuntimeImageResolver resolver() {
        return of(DEFAULTS);
    }

    /** {@link RuntimeImageResolver#of}, plus les registres admis des tests. */
    public static RuntimeImageResolver of(Map<String, String> images) {
        Map<String, Object> source = new HashMap<>();
        images.forEach((name, image) -> source.put(RuntimeImageResolver.PREFIX + name, image));
        source.put(ImageRegistryAllowlist.PROPERTY, ALLOWED_REGISTRIES);
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("runtime-images-test", source));
        return new RuntimeImageResolver(environment);
    }
}
