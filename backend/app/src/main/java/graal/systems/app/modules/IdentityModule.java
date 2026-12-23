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
 * <strong>identity</strong> module — identities, users, groups, roles, identity providers, tenants, Keycloak
 * adapter.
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
 * <p>Reference inventory: {@code backend/FLAGS.md}. This module carries 12: 10 under a
 * flag (including {@code graal.iam.scim}, ADR 0121), and 2 imported without a flag — the {@code
 * ApiConfiguration} of iam and tenant.</p>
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
        graal.systems.iam.ApiConfiguration.class,
        IdentityModule.IamDomain.class,
        IdentityModule.IamExtensionsJdbcIamStorage.class,
        IdentityModule.IamExtensionsKeycloakAdapter.class,
        IdentityModule.IamExtensionsRestApi.class,
        IdentityModule.IamScim.class,
        graal.systems.tenant.ApiConfiguration.class,
        IdentityModule.TenantDomain.class,
        IdentityModule.TenantExtensionsJdbcTenantRegistry.class,
        IdentityModule.TenantExtensionsKeycloakIdentityAdapter.class,
        IdentityModule.TenantExtensionsKubernetesPlatformAdapter.class,
        IdentityModule.TenantExtensionsRestApi.class
})
public class IdentityModule {

    /** iam/domain — graal.systems.iam.domain.DomainConfiguration — flag graal.iam.domain.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.iam.domain.enabled")
    @Import(graal.systems.iam.domain.DomainConfiguration.class)
    public static class IamDomain {
    }

    /** iam/extensions/jdbc-iam-storage — graal.systems.iam.jdbc.IdentityAndUserStorageConfig — flag graal.iam.jdbc-iam-storage.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.iam.jdbc-iam-storage.enabled")
    @Import(graal.systems.iam.jdbc.IdentityAndUserStorageConfig.class)
    public static class IamExtensionsJdbcIamStorage {
    }

    /** iam/extensions/keycloak-adapter — graal.systems.iam.keycloak.KeycloakConfiguration — flag graal.iam.keycloak-adapter.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.iam.keycloak-adapter.enabled")
    @Import(graal.systems.iam.keycloak.KeycloakConfiguration.class)
    public static class IamExtensionsKeycloakAdapter {
    }

    /** iam/extensions/rest-api — graal.systems.iam.api.RestApiConfig — flag graal.iam.rest-api.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.iam.rest-api.enabled")
    @Import(graal.systems.iam.api.RestApiConfig.class)
    public static class IamExtensionsRestApi {
    }

    /**
     * iam/scim — graal.systems.iam.scim.ScimApiConfiguration — flag graal.iam.scim.enabled (ADR 0121, 2026-11-16):
     * SCIM provisioning of a tenant, administration ({@code /scim/configuration}) and server
     * ({@code /scim/v2/{tenantId}/…}). When off: 501 {@code feature_disabled} through the contract fallback.
     */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.iam.scim.enabled")
    @Import(graal.systems.iam.scim.ScimApiConfiguration.class)
    public static class IamScim {
    }

    /** tenant/domain — graal.systems.tenant.domain.DomainConfiguration — flag graal.tenant.domain.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.tenant.domain.enabled")
    @Import(graal.systems.tenant.domain.DomainConfiguration.class)
    public static class TenantDomain {
    }

    /** tenant/extensions/jdbc-tenant-registry — graal.systems.tenant.jdbc.TenantRegistryConfig — flag graal.tenant.jdbc-tenant-registry.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.tenant.jdbc-tenant-registry.enabled")
    @Import(graal.systems.tenant.jdbc.TenantRegistryConfig.class)
    public static class TenantExtensionsJdbcTenantRegistry {
    }

    /** tenant/extensions/keycloak-identity-adapter — graal.systems.tenant.identity.IdentityConfiguration — flag graal.tenant.keycloak-identity-adapter.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.tenant.keycloak-identity-adapter.enabled")
    @Import(graal.systems.tenant.identity.IdentityConfiguration.class)
    public static class TenantExtensionsKeycloakIdentityAdapter {
    }

    /** tenant/extensions/kubernetes-platform-adapter — graal.systems.tenant.adapter.kubernetes.KubernetesPlatformAdapter — flag graal.tenant.kubernetes-platform-adapter.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.tenant.kubernetes-platform-adapter.enabled")
    @Import(graal.systems.tenant.adapter.kubernetes.KubernetesPlatformAdapter.class)
    public static class TenantExtensionsKubernetesPlatformAdapter {
    }

    /** tenant/extensions/rest-api — graal.systems.tenant.api.RestApiConfig — flag graal.tenant.rest-api.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.tenant.rest-api.enabled")
    @Import(graal.systems.tenant.api.RestApiConfig.class)
    public static class TenantExtensionsRestApi {
    }
}
