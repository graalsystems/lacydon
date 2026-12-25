package graal.systems.app.extension;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.extension.PlatformModule;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code GET /api/v1/modules} (ADR 0130): the add-on modules installed next to the platform and what they
 * bring. Any signed-in caller: the console shows or hides the pages of a module from this list, and it
 * carries nothing of a tenant. An empty list is the normal case.
 *
 * <p>The routes of a module live under {@code /api/v1/modules/<id>/}, outside the contract of the platform:
 * without the module they do not exist (404).</p>
 */
@Configuration
public class ModuleRoutes {

    public static final MediaType DATA_MODULES = MediaType.parseMediaType("application/vnd.graal.systems.v1.modules+json;charset=UTF-8");

    @Bean
    public RouterFunction<ServerResponse> platformModuleRoutes(ModuleRegistry registry) {
        Map<String, Object> body = body(registry.modules());
        return RouterFunctions.route()
                .GET("/api/v1/modules", request -> ServerResponse.ok().contentType(DATA_MODULES).bodyValue(body))
                .build();
    }

    static Map<String, Object> body(List<PlatformModule> modules) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("extension_api", PlatformModule.EXTENSION_API);
        body.put("modules", modules.stream().map(module -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", module.id());
            m.put("name", module.name());
            m.put("version", module.version());
            m.put("features", module.features());
            return m;
        }).toList());
        return body;
    }
}
