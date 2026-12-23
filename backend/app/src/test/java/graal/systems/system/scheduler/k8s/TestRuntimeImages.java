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
 * The tests' image table (DP-1, 2026-11-12). It lived in the main code
 * ({@code RuntimeImageResolver.DEFAULTS}) and served as the default for any adapter built by hand;
 * the code no longer has a default image, so the tests set theirs, explicitly. Same references
 * as before: the golden templates ({@code golden/}) remain unchanged. Likewise for the allowed registries of an
 * explicit {@code docker_image} ({@code graal.runtime.allowed-registries}), empty by default in the code.
 */
public final class TestRuntimeImages {

    public static final Map<String, String> DEFAULTS = Map.of(
            RuntimeImageResolver.PYTHON, "registry.example.com/graal-runtime/python:3.11",
            RuntimeImageResolver.SPARK, "registry.example.com/graal-runtime/spark-py:3.5.9",
            RuntimeImageResolver.BASH, "registry.example.com/graal-runtime/toolbox:3.21",
            RuntimeImageResolver.TOOLBOX, "registry.example.com/graal-runtime/toolbox:3.21"
    );

    /** The tests' allowed registry: that of the operator whose images the golden templates carry. */
    public static final String ALLOWED_REGISTRIES = "registry.example.com/";

    private TestRuntimeImages() {
    }

    public static RuntimeImageResolver resolver() {
        return of(DEFAULTS);
    }

    /** {@link RuntimeImageResolver#of}, plus the tests' allowed registries. */
    public static RuntimeImageResolver of(Map<String, String> images) {
        Map<String, Object> source = new HashMap<>();
        images.forEach((name, image) -> source.put(RuntimeImageResolver.PREFIX + name, image));
        source.put(ImageRegistryAllowlist.PROPERTY, ALLOWED_REGISTRIES);
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("runtime-images-test", source));
        return new RuntimeImageResolver(environment);
    }
}
