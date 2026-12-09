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
 * Module <strong>identity</strong> — identites, utilisateurs, groupes, roles, fournisseurs d'identite, locataires, adaptateur Keycloak.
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
 * <p>Inventaire de reference : {@code backend/FLAGS.md}. Ce module en porte 12 : 10 sous
 * drapeau (dont {@code graal.iam.scim}, ADR 0121), et 2 importees sans drapeau — les {@code ApiConfiguration} d'iam et de tenant.</p>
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

    /** iam/domain — graal.systems.iam.domain.DomainConfiguration — drapeau graal.iam.domain.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.iam.domain.enabled")
    @Import(graal.systems.iam.domain.DomainConfiguration.class)
    public static class IamDomain {
    }

    /** iam/extensions/jdbc-iam-storage — graal.systems.iam.jdbc.IdentityAndUserStorageConfig — drapeau graal.iam.jdbc-iam-storage.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.iam.jdbc-iam-storage.enabled")
    @Import(graal.systems.iam.jdbc.IdentityAndUserStorageConfig.class)
    public static class IamExtensionsJdbcIamStorage {
    }

    /** iam/extensions/keycloak-adapter — graal.systems.iam.keycloak.KeycloakConfiguration — drapeau graal.iam.keycloak-adapter.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.iam.keycloak-adapter.enabled")
    @Import(graal.systems.iam.keycloak.KeycloakConfiguration.class)
    public static class IamExtensionsKeycloakAdapter {
    }

    /** iam/extensions/rest-api — graal.systems.iam.api.RestApiConfig — drapeau graal.iam.rest-api.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.iam.rest-api.enabled")
    @Import(graal.systems.iam.api.RestApiConfig.class)
    public static class IamExtensionsRestApi {
    }

    /**
     * iam/scim — graal.systems.iam.scim.ScimApiConfiguration — drapeau graal.iam.scim.enabled (ADR 0121, 2026-11-16) :
     * le provisionnement SCIM d'un locataire, administration ({@code /scim/configuration}) et serveur
     * ({@code /scim/v2/{tenantId}/…}). Coupé : 501 {@code feature_disabled} par le repli du contrat.
     */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.iam.scim.enabled")
    @Import(graal.systems.iam.scim.ScimApiConfiguration.class)
    public static class IamScim {
    }

    /** tenant/domain — graal.systems.tenant.domain.DomainConfiguration — drapeau graal.tenant.domain.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.tenant.domain.enabled")
    @Import(graal.systems.tenant.domain.DomainConfiguration.class)
    public static class TenantDomain {
    }

    /** tenant/extensions/jdbc-tenant-registry — graal.systems.tenant.jdbc.TenantRegistryConfig — drapeau graal.tenant.jdbc-tenant-registry.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.tenant.jdbc-tenant-registry.enabled")
    @Import(graal.systems.tenant.jdbc.TenantRegistryConfig.class)
    public static class TenantExtensionsJdbcTenantRegistry {
    }

    /** tenant/extensions/keycloak-identity-adapter — graal.systems.tenant.identity.IdentityConfiguration — drapeau graal.tenant.keycloak-identity-adapter.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.tenant.keycloak-identity-adapter.enabled")
    @Import(graal.systems.tenant.identity.IdentityConfiguration.class)
    public static class TenantExtensionsKeycloakIdentityAdapter {
    }

    /** tenant/extensions/kubernetes-platform-adapter — graal.systems.tenant.adapter.kubernetes.KubernetesPlatformAdapter — drapeau graal.tenant.kubernetes-platform-adapter.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.tenant.kubernetes-platform-adapter.enabled")
    @Import(graal.systems.tenant.adapter.kubernetes.KubernetesPlatformAdapter.class)
    public static class TenantExtensionsKubernetesPlatformAdapter {
    }

    /** tenant/extensions/rest-api — graal.systems.tenant.api.RestApiConfig — drapeau graal.tenant.rest-api.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.tenant.rest-api.enabled")
    @Import(graal.systems.tenant.api.RestApiConfig.class)
    public static class TenantExtensionsRestApi {
    }
}
