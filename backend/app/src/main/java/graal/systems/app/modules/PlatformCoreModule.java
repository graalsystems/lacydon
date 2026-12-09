package graal.systems.app.modules;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * Module <strong>platform-core</strong> — le socle : Jackson partage, securite REST, RBAC, R2DBC/Liquibase, client Kubernetes, IP publiques, coffre.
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
 * <p>Inventaire de reference : {@code backend/FLAGS.md}. Ce module en porte 9 : 3 sous
 * drapeau ({@code kubernetes-core}, {@code public-ips}, {@code vault-adapter}), et 6 importees sans drapeau —
 * {@code RbacSecurityConfiguration}, {@code RestApiSecurityConfig}, et depuis le 2026-11-05 le socle
 * ({@code SharedCommonConfig}, {@code ProtectedLiquibaseConfiguration}, {@code R2dbcConfiguration},
 * {@code NettyConfiguration} : ADR 0107, lot 6).</p>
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
        // Le socle, importé SANS drapeau (décision du 2026-11-05, ADR 0107 lot 6) : shared.common (coupé, rien ne
        // démarrait), shared.jdbc-core (la connexion à la base ; coupé, Boot la remplaçait par la sienne) et
        // shared.netty-common (le journal d'accès Netty, aucune opération) n'étaient pas des fonctions qu'on coupe.
        graal.systems.common.SharedCommonConfig.class,
        graal.systems.jdbc.r2dbc.ProtectedLiquibaseConfiguration.class,
        graal.systems.jdbc.r2dbc.R2dbcConfiguration.class,
        graal.systems.netty.NettyConfiguration.class,
        PlatformCoreModule.SharedKubernetesCore.class,
        PlatformCoreModule.SharedPublicIps.class,
        graal.systems.security.rbac.RbacSecurityConfiguration.class,
        graal.systems.rest.security.RestApiSecurityConfig.class,
        PlatformCoreModule.SharedVaultAdapter.class
})
public class PlatformCoreModule {

    /** shared/kubernetes-core — graal.systems.k8s.CoreKubernetesConfig — drapeau graal.shared.kubernetes-core.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.shared.kubernetes-core.enabled")
    @Import(graal.systems.k8s.CoreKubernetesConfig.class)
    public static class SharedKubernetesCore {
    }

    /** shared/public-ips — graal.systems.network.PublicIpServiceManagerConfiguration — drapeau graal.shared.public-ips.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.shared.public-ips.enabled")
    @Import(graal.systems.network.PublicIpServiceManagerConfiguration.class)
    public static class SharedPublicIps {
    }

    /** shared/vault-adapter — graal.systems.vault.VaultConfiguration — drapeau graal.shared.vault-adapter.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.shared.vault-adapter.enabled")
    @Import(graal.systems.vault.VaultConfiguration.class)
    public static class SharedVaultAdapter {
    }
}
