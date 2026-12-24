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
 * <strong>engagement</strong> module — what talks to the user and what bills: notifications, support, billing,
 * application firewall.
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
 * <p>Reference inventory: {@code backend/FLAGS.md}. This module carries 20: 16 under a
 * flag, and 4 imported without a flag — the {@code ApiConfiguration} of billing, firewall, notification and
 * support.</p>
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

    /** billing/domain — graal.systems.billing.domain.DomainConfiguration — flag graal.billing.domain.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.billing.domain.enabled")
    @Import(graal.systems.billing.domain.DomainConfiguration.class)
    public static class BillingDomain {
    }

    /** billing/extensions/jdbc-billing-storage — graal.systems.billing.jdbc.BillingStorageConfig — flag graal.billing.jdbc-billing-storage.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.billing.jdbc-billing-storage.enabled")
    // + the payment providers (L01, ADR 0036): the manual one writes its mandates to s_billing.
    @Import({graal.systems.billing.jdbc.BillingStorageConfig.class, graal.systems.billing.payment.PaymentProviderConfig.class})
    public static class BillingExtensionsJdbcBillingStorage {
    }

    /** billing/extensions/rest-api — graal.systems.billing.api.RestApiConfig — flag graal.billing.rest-api.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.billing.rest-api.enabled")
    @Import(graal.systems.billing.api.RestApiConfig.class)
    public static class BillingExtensionsRestApi {
    }

    /** firewall/domain — graal.systems.firewall.domain.DomainConfiguration — flag graal.firewall.domain.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.firewall.domain.enabled")
    @Import(graal.systems.firewall.domain.DomainConfiguration.class)
    public static class FirewallDomain {
    }

    /** firewall/extensions/common-rest-api — graal.systems.firewall.api.common.CommonRestApiConfig — flag graal.firewall.common-rest-api.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.firewall.common-rest-api.enabled")
    @Import(graal.systems.firewall.api.common.CommonRestApiConfig.class)
    public static class FirewallExtensionsCommonRestApi {
    }

    /** firewall/extensions/jdbc-firewall-storage — graal.systems.firewall.storage.jdbc.FirewallStorageConfig — flag graal.firewall.jdbc-firewall-storage.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.firewall.jdbc-firewall-storage.enabled")
    @Import(graal.systems.firewall.storage.jdbc.FirewallStorageConfig.class)
    public static class FirewallExtensionsJdbcFirewallStorage {
    }

    /**
     * firewall/extensions/rest-api — graal.systems.firewall.api.RestApiConfig — flag
     * graal.firewall.rest-api.enabled. CASCADES from graal.firewall.common-rest-api.enabled: its handlers inject the
     * TenantWebArgumentResolver of common-rest-api. When common is off, this module is off too, and its
     * routes fall into the contract fallback (501) instead of preventing startup (C7).
     */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag({"graal.firewall.rest-api.enabled", "graal.firewall.common-rest-api.enabled"})
    @Import(graal.systems.firewall.api.RestApiConfig.class)
    public static class FirewallExtensionsRestApi {
    }

    /** notification/domain — graal.systems.notification.domain.DomainConfiguration — flag graal.notification.domain.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.notification.domain.enabled")
    @Import(graal.systems.notification.domain.DomainConfiguration.class)
    public static class NotificationDomain {
    }

    /** notification/extensions/jdbc-notification-registry — graal.systems.notification.jdbc.NotificationRepositoryConfig — flag graal.notification.jdbc-notification-registry.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.notification.jdbc-notification-registry.enabled")
    @Import(graal.systems.notification.jdbc.NotificationRepositoryConfig.class)
    public static class NotificationExtensionsJdbcNotificationRegistry {
    }

    /** notification/extensions/rest-api — graal.systems.notification.api.RestApiConfig — flag graal.notification.rest-api.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.notification.rest-api.enabled")
    @Import(graal.systems.notification.api.RestApiConfig.class)
    public static class NotificationExtensionsRestApi {
    }

    /** notification/extensions/simple-mail-provider — graal.systems.notification.mail.SimpleMailConfig — flag graal.notification.simple-mail-provider.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.notification.simple-mail-provider.enabled")
    @Import(graal.systems.notification.mail.SimpleMailConfig.class)
    public static class NotificationExtensionsSimpleMailProvider {
    }

    /** notification/extensions/teams-webhook-provider — graal.systems.notification.teams.TeamsWebhookConfig — flag graal.notification.teams-webhook-provider.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.notification.teams-webhook-provider.enabled")
    @Import(graal.systems.notification.teams.TeamsWebhookConfig.class)
    public static class NotificationExtensionsTeamsWebhookProvider {
    }

    /**
     * notification/extensions/websocket — graal.systems.notification.websocket.WebSocketConfig — flag
     * graal.notification.websocket.enabled. Decided at run time (ADR 0107, lot 2): when off, {@code RuntimeFlagGate}
     * neutralizes the handshake filter and the websocket routing table, and {@code DisabledRoutes} returns
     * 501 on {@code /push}.
     */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.notification.websocket.enabled")
    @Import(graal.systems.notification.websocket.WebSocketConfig.class)
    public static class NotificationExtensionsWebsocket {
    }

    /** support/domain — graal.systems.support.domain.DomainConfiguration — flag graal.support.domain.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.support.domain.enabled")
    @Import(graal.systems.support.domain.DomainConfiguration.class)
    public static class SupportDomain {
    }

    /** support/extensions/jdbc-support-registry — graal.systems.support.jdbc.SupportRepositoryConfig — flag graal.support.jdbc-support-registry.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.support.jdbc-support-registry.enabled")
    @Import(graal.systems.support.jdbc.SupportRepositoryConfig.class)
    public static class SupportExtensionsJdbcSupportRegistry {
    }

    /** support/extensions/rest-api — graal.systems.support.api.RestApiConfig — flag graal.support.rest-api.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.support.rest-api.enabled")
    @Import(graal.systems.support.api.RestApiConfig.class)
    public static class SupportExtensionsRestApi {
    }
}
