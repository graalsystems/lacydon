package graal.systems.ai.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.LlmModel;
import graal.systems.ai.LlmProvider;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * Les réglages de la passerelle (préfixe {@code graal.ai}, variables {@code GRAAL_AI_*} :
 * {@code application.yml}).
 *
 * <h2>Le fournisseur de plateforme</h2>
 * <p>{@code graal.ai.platform-provider.url} désigne le serveur de modèles que le chart déploie
 * (composant {@code llm}, ADR 0080 §3). Il sert TOUS les locataires, sous l'identifiant réservé
 * {@value LlmProvider#PLATFORM_ID}, sans ligne en base. Vide : pas de fournisseur de plateforme, et
 * seuls les fournisseurs déclarés par un locataire répondent.</p>
 */
@Component
public class AiSettings {

    private final String platformUrl;
    private final String platformKind;
    private final String platformApiKey;
    private final List<String> platformChatModels;
    private final List<String> platformEmbeddingModels;
    private final long defaultDailyTokenLimit;
    private final int defaultMaxTokens;
    private final int maxCompletionTokens;
    private final Duration upstreamTimeout;

    public AiSettings(
            @Value("${graal.ai.platform-provider.url:}") String platformUrl,
            @Value("${graal.ai.platform-provider.kind:ollama}") String platformKind,
            @Value("${graal.ai.platform-provider.api-key:}") String platformApiKey,
            @Value("${graal.ai.platform-provider.chat-models:}") String platformChatModels,
            @Value("${graal.ai.platform-provider.embedding-models:nomic-embed-text}") String platformEmbeddingModels,
            @Value("${graal.ai.default-daily-token-limit:200000}") long defaultDailyTokenLimit,
            @Value("${graal.ai.default-max-tokens:512}") int defaultMaxTokens,
            @Value("${graal.ai.max-completion-tokens:4096}") int maxCompletionTokens,
            @Value("${graal.ai.upstream-timeout:PT180S}") Duration upstreamTimeout) {
        this.platformUrl = StringUtils.trimToEmpty(platformUrl);
        this.platformKind = StringUtils.defaultIfBlank(platformKind, "ollama");
        this.platformApiKey = StringUtils.trimToNull(platformApiKey);
        this.platformChatModels = split(platformChatModels);
        this.platformEmbeddingModels = split(platformEmbeddingModels);
        this.defaultDailyTokenLimit = Math.max(0, defaultDailyTokenLimit);
        this.defaultMaxTokens = Math.max(1, defaultMaxTokens);
        this.maxCompletionTokens = Math.max(this.defaultMaxTokens, maxCompletionTokens);
        this.upstreamTimeout = upstreamTimeout == null ? Duration.ofSeconds(180) : upstreamTimeout;
    }

    static List<String> split(String list) {
        if (StringUtils.isBlank(list)) {
            return List.of();
        }
        return Arrays.stream(list.split(",")).map(String::trim).filter(s -> !s.isEmpty()).distinct().toList();
    }

    /** Le fournisseur de plateforme, s'il est configuré. */
    public Optional<LlmProvider> platformProvider() {
        if (this.platformUrl.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new LlmProvider(LlmProvider.PLATFORM_ID, null, "graal (plateforme)", this.platformKind,
                this.platformUrl, null, true, "Le serveur de modèles déployé avec graal (composant llm)", Instant.EPOCH,
                Instant.EPOCH, true));
    }

    /** La clé de l'amont de plateforme, en clair (variable d'environnement), ou {@code null}. */
    public String platformApiKey() {
        return this.platformApiKey;
    }

    /** Les modèles de plateforme, exposés sous leur nom amont. */
    public List<LlmModel> platformModels() {
        if (this.platformUrl.isEmpty()) {
            return List.of();
        }
        List<LlmModel> models = new ArrayList<>();
        for (String name : this.platformChatModels) {
            models.add(new LlmModel("platform:" + name, null, LlmProvider.PLATFORM_ID, name, name, LlmModel.CHAT, null,
                    true, Instant.EPOCH, Instant.EPOCH, true));
        }
        for (String name : this.platformEmbeddingModels) {
            models.add(new LlmModel("platform:" + name, null, LlmProvider.PLATFORM_ID, name, name, LlmModel.EMBEDDING,
                    null, true, Instant.EPOCH, Instant.EPOCH, true));
        }
        return models;
    }

    /** Le modèle de plateforme pris quand l'appelant n'en nomme pas, pour cette capacité. */
    public Optional<String> defaultModel(String capability) {
        List<String> names = LlmModel.EMBEDDING.equals(capability) ? this.platformEmbeddingModels : this.platformChatModels;
        return this.platformUrl.isEmpty() || names.isEmpty() ? Optional.empty() : Optional.of(names.getFirst());
    }

    public long defaultDailyTokenLimit() {
        return this.defaultDailyTokenLimit;
    }

    public int defaultMaxTokens() {
        return this.defaultMaxTokens;
    }

    public int maxCompletionTokens() {
        return this.maxCompletionTokens;
    }

    public Duration upstreamTimeout() {
        return this.upstreamTimeout;
    }
}
