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
 * Module <strong>catalog</strong> — catalogue de donnees : couches, bases, tables, champs.
 *
 * <p>Etape 2 de l'ordre anti-casse du plan : les configurations ne sont plus decouvertes par
 * auto-configuration, elles sont <strong>importees explicitement</strong>, une par une. La liste
 * ci-dessous EST le tableau des drapeaux : une ligne = une configuration = une propriete
 * {@code graal.<service>.<module>.enabled}. Mettre la propriete a {@code false} retire la
 * configuration du contexte. Le contrat reste stable : une route dont l'adaptateur est absent
 * repond <strong>501 {@code feature_disabled}</strong>, jamais 404 — voir
 * {@code graal.systems.app.disabled}. Exception depuis le 2026-11-04 (ADR 0107) : une
 * classe interne sous {@link RuntimeFlag} garde sa configuration dans le contexte, et c'est
 * {@code RuntimeFlagGate} qui neutralise au demarrage ce qu'elle sert (routes, filtres web, ports) — meme 501.</p>
 *
 * <p>Inventaire de reference : {@code backend/FLAGS.md}. Ce module en porte 4 : 3 sous
 * drapeau, et 1 importee sans drapeau — l'{@code ApiConfiguration} de meta.</p>
 *
 * <p><strong>Pourquoi certaines configurations n'ont pas de drapeau</strong> (C7, 2026-09-28) : elles
 * ne definissent AUCUN bean (au plus un {@code @PostConstruct} qui enregistre BouncyCastle). Leur
 * drapeau a {@code false} ne coupait rien et aucune operation ne pouvait repondre 501 : c'etait
 * un interrupteur qui ment. {@code FeatureFlagsContractTest#everyFlagCutsSomething} refuse
 * desormais un drapeau dont la configuration est vide. Elles restent importees : leur module
 * porte les ports et les modeles dont les autres ont besoin.</p>
 */
@Configuration(proxyBeanMethods = false)
@Import({
        graal.systems.meta.ApiConfiguration.class,
        CatalogModule.MetaDomain.class,
        CatalogModule.MetaExtensionsJdbcMetaStorage.class,
        CatalogModule.MetaExtensionsRestApi.class
})
public class CatalogModule {

    /** meta/domain — graal.systems.meta.domain.DomainConfiguration — drapeau graal.meta.domain.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.meta.domain.enabled")
    @Import(graal.systems.meta.domain.DomainConfiguration.class)
    public static class MetaDomain {
    }

    /** meta/extensions/jdbc-meta-storage — graal.systems.meta.jdbc.MetaStorageConfig — drapeau graal.meta.jdbc-meta-storage.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.meta.jdbc-meta-storage.enabled")
    @Import(graal.systems.meta.jdbc.MetaStorageConfig.class)
    public static class MetaExtensionsJdbcMetaStorage {
    }

    /** meta/extensions/rest-api — graal.systems.meta.api.RestApiConfig — drapeau graal.meta.rest-api.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.meta.rest-api.enabled")
    @Import(graal.systems.meta.api.RestApiConfig.class)
    public static class MetaExtensionsRestApi {
    }
}
