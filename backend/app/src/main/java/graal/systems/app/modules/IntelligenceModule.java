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
 * Module <strong>ai</strong> — la passerelle LLM souveraine, le RAG, les assistants, la gouvernance des
 * agents (ADR 0080). Même règle que les cinq autres : une configuration importée par drapeau
 * {@code graal.ai.<module>.enabled}, vrai par défaut ; coupé, ce qui en dépend répond
 * <strong>501 {@code feature_disabled}</strong> ({@code DisabledModulePorts}, repli du contrat).
 */
@Configuration(proxyBeanMethods = false)
@Import({
        IntelligenceModule.AiDomain.class,
        IntelligenceModule.AiStorage.class,
        IntelligenceModule.AiUpstream.class,
        IntelligenceModule.AiRestApi.class
})
public class IntelligenceModule {

    /** ai/domain — graal.systems.ai.domain.AiDomainConfiguration — drapeau graal.ai.domain.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.ai.domain.enabled")
    @Import(graal.systems.ai.domain.AiDomainConfiguration.class)
    public static class AiDomain {
    }

    /** ai/jdbc — graal.systems.ai.jdbc.AiStorageConfiguration — drapeau graal.ai.jdbc-storage.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.ai.jdbc-storage.enabled")
    @Import(graal.systems.ai.jdbc.AiStorageConfiguration.class)
    public static class AiStorage {
    }

    /** ai/upstream — graal.systems.ai.upstream.AiUpstreamConfiguration — drapeau graal.ai.upstream.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.ai.upstream.enabled")
    @Import(graal.systems.ai.upstream.AiUpstreamConfiguration.class)
    public static class AiUpstream {
    }

    /** ai/api — graal.systems.ai.api.AiRestApiConfiguration — drapeau graal.ai.rest-api.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.ai.rest-api.enabled")
    @Import(graal.systems.ai.api.AiRestApiConfiguration.class)
    public static class AiRestApi {
    }
}
