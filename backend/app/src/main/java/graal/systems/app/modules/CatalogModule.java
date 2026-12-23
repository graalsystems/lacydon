package graal.systems.app.modules;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * <strong>catalog</strong> module — data catalog: layers, databases, tables, fields.
 *
 * <p>Step 2 of the anti-breakage order of the plan: configurations are no longer discovered by
 * auto-configuration, they are <strong>imported explicitly</strong>, one by one. The list
 * below IS the flag table: one line = one configuration = one
 * {@code graal.<service>.<module>.enabled} property. Setting the property to {@code false} removes the
 * configuration from the context. The contract stays stable: a route whose adapter is absent
 * answers <strong>501 {@code feature_disabled}</strong>, never 404 — see
 * {@code graal.systems.app.disabled}. Exception since 2026-11-04 (ADR 0107): an
 * inner class under {@link RuntimeFlag} keeps its configuration in the context, and it is
 * {@code RuntimeFlagGate} that neutralizes at startup what it serves (routes, web filters, ports) — same
 * 501.</p>
 *
 * <p>Reference inventory: {@code backend/FLAGS.md}. This module carries 4: 3 under a
 * flag, and 1 imported without a flag — meta's {@code ApiConfiguration}.</p>
 *
 * <p><strong>Why some configurations have no flag</strong> (C7, 2026-09-28): they
 * define NO bean (at most a {@code @PostConstruct} that registers BouncyCastle). Their
 * flag set to {@code false} switched nothing off and no operation could answer 501: it was
 * a switch that lies. {@code FeatureFlagsContractTest#everyFlagCutsSomething} now
 * refuses a flag whose configuration is empty. They remain imported: their module
 * carries the ports and models that the others need.</p>
 */
@Configuration(proxyBeanMethods = false)
@Import({
        graal.systems.meta.ApiConfiguration.class,
        CatalogModule.MetaDomain.class,
        CatalogModule.MetaExtensionsJdbcMetaStorage.class,
        CatalogModule.MetaExtensionsRestApi.class
})
public class CatalogModule {

    /** meta/domain — graal.systems.meta.domain.DomainConfiguration — flag graal.meta.domain.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.meta.domain.enabled")
    @Import(graal.systems.meta.domain.DomainConfiguration.class)
    public static class MetaDomain {
    }

    /** meta/extensions/jdbc-meta-storage — graal.systems.meta.jdbc.MetaStorageConfig — flag graal.meta.jdbc-meta-storage.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.meta.jdbc-meta-storage.enabled")
    @Import(graal.systems.meta.jdbc.MetaStorageConfig.class)
    public static class MetaExtensionsJdbcMetaStorage {
    }

    /** meta/extensions/rest-api — graal.systems.meta.api.RestApiConfig — flag graal.meta.rest-api.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.meta.rest-api.enabled")
    @Import(graal.systems.meta.api.RestApiConfig.class)
    public static class MetaExtensionsRestApi {
    }
}
