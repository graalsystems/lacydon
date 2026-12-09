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
 * Module <strong>engagement</strong> — ce qui parle a l'utilisateur et ce qui facture : notifications, support, facturation, pare-feu applicatif.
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
 * <p>Inventaire de reference : {@code backend/FLAGS.md}. Ce module en porte 20 : 16 sous
 * drapeau, et 4 importees sans drapeau — les {@code ApiConfiguration} de billing, firewall, notification et support.</p>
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
        graal.systems.billing.ApiConfiguration.class,
        EngagementModule.BillingDomain.class,
        EngagementModule.BillingExtensionsJdbcBillingStorage.class,
        EngagementModule.BillingExtensionsRestApi.class,
        graal.systems.firewall.ApiConfiguration.class,
        EngagementModule.FirewallDomain.class,
        EngagementModule.FirewallExtensionsCommonRestApi.class,
        EngagementModule.FirewallExtensionsJdbcFirewallStorage.class,
        EngagementModule.FirewallExtensionsRestApi.class,
        graal.systems.notification.ApiConfiguration.class,
        EngagementModule.NotificationDomain.class,
        EngagementModule.NotificationExtensionsJdbcNotificationRegistry.class,
        EngagementModule.NotificationExtensionsRestApi.class,
        EngagementModule.NotificationExtensionsSimpleMailProvider.class,
        EngagementModule.NotificationExtensionsTeamsWebhookProvider.class,
        EngagementModule.NotificationExtensionsWebsocket.class,
        graal.systems.support.ApiConfiguration.class,
        EngagementModule.SupportDomain.class,
        EngagementModule.SupportExtensionsJdbcSupportRegistry.class,
        EngagementModule.SupportExtensionsRestApi.class
})
public class EngagementModule {

    /** billing/domain — graal.systems.billing.domain.DomainConfiguration — drapeau graal.billing.domain.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.billing.domain.enabled")
    @Import(graal.systems.billing.domain.DomainConfiguration.class)
    public static class BillingDomain {
    }

    /** billing/extensions/jdbc-billing-storage — graal.systems.billing.jdbc.BillingStorageConfig — drapeau graal.billing.jdbc-billing-storage.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.billing.jdbc-billing-storage.enabled")
    // + les fournisseurs de paiement (L01, ADR 0036) : le manuel écrit ses mandats dans s_billing.
    @Import({graal.systems.billing.jdbc.BillingStorageConfig.class, graal.systems.billing.payment.PaymentProviderConfig.class})
    public static class BillingExtensionsJdbcBillingStorage {
    }

    /** billing/extensions/rest-api — graal.systems.billing.api.RestApiConfig — drapeau graal.billing.rest-api.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.billing.rest-api.enabled")
    @Import(graal.systems.billing.api.RestApiConfig.class)
    public static class BillingExtensionsRestApi {
    }

    /** firewall/domain — graal.systems.firewall.domain.DomainConfiguration — drapeau graal.firewall.domain.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.firewall.domain.enabled")
    @Import(graal.systems.firewall.domain.DomainConfiguration.class)
    public static class FirewallDomain {
    }

    /** firewall/extensions/common-rest-api — graal.systems.firewall.api.common.CommonRestApiConfig — drapeau graal.firewall.common-rest-api.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.firewall.common-rest-api.enabled")
    @Import(graal.systems.firewall.api.common.CommonRestApiConfig.class)
    public static class FirewallExtensionsCommonRestApi {
    }

    /** firewall/extensions/jdbc-firewall-storage — graal.systems.firewall.storage.jdbc.FirewallStorageConfig — drapeau graal.firewall.jdbc-firewall-storage.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.firewall.jdbc-firewall-storage.enabled")
    @Import(graal.systems.firewall.storage.jdbc.FirewallStorageConfig.class)
    public static class FirewallExtensionsJdbcFirewallStorage {
    }

    /**
     * firewall/extensions/rest-api — graal.systems.firewall.api.RestApiConfig — drapeau graal.firewall.rest-api.enabled.
     * En CASCADE sur graal.firewall.common-rest-api.enabled : ses handlers injectent le
     * TenantWebArgumentResolver de common-rest-api. Common coupe, ce module l'est aussi, et ses
     * routes tombent dans le repli du contrat (501) au lieu d'empecher le demarrage (C7).
     */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag({"graal.firewall.rest-api.enabled", "graal.firewall.common-rest-api.enabled"})
    @Import(graal.systems.firewall.api.RestApiConfig.class)
    public static class FirewallExtensionsRestApi {
    }

    /** notification/domain — graal.systems.notification.domain.DomainConfiguration — drapeau graal.notification.domain.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.notification.domain.enabled")
    @Import(graal.systems.notification.domain.DomainConfiguration.class)
    public static class NotificationDomain {
    }

    /** notification/extensions/jdbc-notification-registry — graal.systems.notification.jdbc.NotificationRepositoryConfig — drapeau graal.notification.jdbc-notification-registry.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.notification.jdbc-notification-registry.enabled")
    @Import(graal.systems.notification.jdbc.NotificationRepositoryConfig.class)
    public static class NotificationExtensionsJdbcNotificationRegistry {
    }

    /** notification/extensions/rest-api — graal.systems.notification.api.RestApiConfig — drapeau graal.notification.rest-api.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.notification.rest-api.enabled")
    @Import(graal.systems.notification.api.RestApiConfig.class)
    public static class NotificationExtensionsRestApi {
    }

    /** notification/extensions/simple-mail-provider — graal.systems.notification.mail.SimpleMailConfig — drapeau graal.notification.simple-mail-provider.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.notification.simple-mail-provider.enabled")
    @Import(graal.systems.notification.mail.SimpleMailConfig.class)
    public static class NotificationExtensionsSimpleMailProvider {
    }

    /** notification/extensions/teams-webhook-provider — graal.systems.notification.teams.TeamsWebhookConfig — drapeau graal.notification.teams-webhook-provider.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.notification.teams-webhook-provider.enabled")
    @Import(graal.systems.notification.teams.TeamsWebhookConfig.class)
    public static class NotificationExtensionsTeamsWebhookProvider {
    }

    /**
     * notification/extensions/websocket — graal.systems.notification.websocket.WebSocketConfig — drapeau
     * graal.notification.websocket.enabled. Decide a l'execution (ADR 0107, lot 2) : coupe, {@code RuntimeFlagGate}
     * neutralise le filtre de poignee de main et la table de routage du websocket, et {@code DisabledRoutes} rend
     * 501 sur {@code /push}.
     */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.notification.websocket.enabled")
    @Import(graal.systems.notification.websocket.WebSocketConfig.class)
    public static class NotificationExtensionsWebsocket {
    }

    /** support/domain — graal.systems.support.domain.DomainConfiguration — drapeau graal.support.domain.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.support.domain.enabled")
    @Import(graal.systems.support.domain.DomainConfiguration.class)
    public static class SupportDomain {
    }

    /** support/extensions/jdbc-support-registry — graal.systems.support.jdbc.SupportRepositoryConfig — drapeau graal.support.jdbc-support-registry.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.support.jdbc-support-registry.enabled")
    @Import(graal.systems.support.jdbc.SupportRepositoryConfig.class)
    public static class SupportExtensionsJdbcSupportRegistry {
    }

    /** support/extensions/rest-api — graal.systems.support.api.RestApiConfig — drapeau graal.support.rest-api.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.support.rest-api.enabled")
    @Import(graal.systems.support.api.RestApiConfig.class)
    public static class SupportExtensionsRestApi {
    }
}
