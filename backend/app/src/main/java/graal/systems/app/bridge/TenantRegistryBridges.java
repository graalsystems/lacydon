package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Le registre des locataires, lu EN MEMOIRE.
 *
 * <h2>La recursion que ceci supprime</h2>
 * <p>Huit modules declarent chacun leur propre interface {@code TenantRegistryAdapter}, et les
 * huit n'avaient qu'une implementation : un appel HTTP {@code GET /api/v1/tenants/&lt;id&gt;} vers
 * le service {@code tenant-api} voisin. En monolithe, ce voisin, c'est soi-meme.</p>
 *
 * <p>Or la chaine de securite resout le locataire du jeton par
 * {@code TenantManagerInputPort::findTenantById} — donc par cet adaptateur — sur CHAQUE requete
 * authentifiee. Le resultat, mesure le 2026-09-25 en demarrant l'image contre un vrai Keycloak :</p>
 * <pre>
 *   GET /api/v1/tenants            (jeton platform-admin valide)
 *     -&gt; chaine de securite -&gt; Feign GET /api/v1/tenants/graal-admin  (sur soi-meme)
 *        -&gt; chaine de securite -&gt; Feign GET /api/v1/tenants/graal-admin
 *           -&gt; ... jusqu'a epuisement des connexions
 *   "GET /api/v1/tenants" 500 en 60451 ms   (Read timed out)
 * </pre>
 * <p>Avant que les intercepteurs OIDC des clients Feign ne soient branches, l'appel interne
 * partait SANS jeton : il echouait en 401 des le premier tour. La recursion etait donc masquee
 * par une autre panne, et le symptome visible etait un 500 immediat au lieu d'un 500 a 60 s.
 * Dans les deux cas : <strong>aucune requete authentifiee ne pouvait aboutir</strong>.</p>
 *
 * <h2>Ce que fait ce fichier</h2>
 * <p>Les huit extensions {@code remote-tenant-registry} ont d'abord ete coupees par drapeau, puis
 * supprimees avec leurs drapeaux (chantier C3, 2026-09-27). Les huit ponts ci-dessous sont
 * desormais la seule implementation de ces ports : ils delèguent a l'adaptateur R2DBC du module
 * {@code tenant} — la source de verite, celle qui lit vraiment la table {@code s_tenant.tenant}.
 * Un appel en memoire, sans jeton a se presenter a soi-meme, sans aller-retour reseau.</p>
 *
 * <p>C'etait la premiere tranche de l'etape S6 du plan (remplacer les 57 clients Feign par des
 * ponts in-process), faite en premier parce que c'etait la seule sur le chemin de TOUTES les
 * requetes. Le chantier C6 (2026-09-27) a fait le reste : {@link IamBridges},
 * {@link NotificationBridges}, {@link BillingBridges}, {@link MetaBridges}, {@link FirewallBridges}.</p>
 *
 * <h2>Un ecart de comportement, assume</h2>
 * <p>L'adaptateur distant traduisait un 4xx en {@code TENANT_NOT_FOUND}. L'adaptateur R2DBC rend
 * un {@code Mono} vide. Pour un locataire inconnu sur une route authentifiee, la reponse passe
 * donc de 500 a 401 — ce qui est a la fois plus juste et moins bavard : l'API ne dit plus a un
 * porteur de jeton si un identifiant de locataire existe.</p>
 */
@Configuration(proxyBeanMethods = false)
public class TenantRegistryBridges {

    /** Le registre qui lit la base. Tous les ponts ci-dessous lui delèguent. */
    private final graal.systems.tenant.adapter.TenantRegistryAdapter source;

    public TenantRegistryBridges(graal.systems.tenant.adapter.TenantRegistryAdapter source) {
        this.source = source;
    }

    @Bean
    public graal.systems.system.adapter.TenantRegistryAdapter systemTenantRegistryBridge() {
        return new graal.systems.system.adapter.TenantRegistryAdapter() {
            @Override
            public Mono<Tenant> findTenantById(String id) {
                return source.findTenantById(id);
            }

            @Override
            public Flux<Tenant> findTenants() {
                return source.findTenants();
            }
        };
    }

    @Bean
    public graal.systems.meta.adapter.TenantRegistryAdapter metaTenantRegistryBridge() {
        return new graal.systems.meta.adapter.TenantRegistryAdapter() {
            @Override
            public Mono<Tenant> findTenantById(String id) {
                return source.findTenantById(id);
            }

            @Override
            public Flux<Tenant> findTenants() {
                return source.findTenants();
            }
        };
    }

    @Bean
    public graal.systems.iam.adapter.TenantRegistryAdapter iamTenantRegistryBridge() {
        return new graal.systems.iam.adapter.TenantRegistryAdapter() {
            @Override
            public Mono<Tenant> findTenantById(String id) {
                return source.findTenantById(id);
            }

            @Override
            public Flux<Tenant> findTenants() {
                return source.findTenants();
            }
        };
    }

    @Bean
    public graal.systems.code.adapter.TenantRegistryAdapter codeTenantRegistryBridge() {
        return new graal.systems.code.adapter.TenantRegistryAdapter() {
            @Override
            public Mono<Tenant> findTenantById(String id) {
                return source.findTenantById(id);
            }

            @Override
            public Flux<Tenant> findTenants() {
                return source.findTenants();
            }
        };
    }

    @Bean
    public graal.systems.billing.adapter.TenantRegistryAdapter billingTenantRegistryBridge() {
        return new graal.systems.billing.adapter.TenantRegistryAdapter() {
            @Override
            public Mono<Tenant> findTenantById(String id) {
                return source.findTenantById(id);
            }

            @Override
            public Flux<Tenant> findTenants() {
                return source.findTenants();
            }
        };
    }

    @Bean
    public graal.systems.notification.adapter.TenantRegistryAdapter notificationTenantRegistryBridge() {
        return new graal.systems.notification.adapter.TenantRegistryAdapter() {
            @Override
            public Mono<Tenant> findTenantById(String id) {
                return source.findTenantById(id);
            }

            @Override
            public Flux<Tenant> findTenants() {
                return source.findTenants();
            }
        };
    }

    @Bean
    public graal.systems.firewall.adapter.TenantRegistryAdapter firewallTenantRegistryBridge() {
        return new graal.systems.firewall.adapter.TenantRegistryAdapter() {
            @Override
            public Mono<Tenant> findTenantById(String id) {
                return source.findTenantById(id);
            }

            @Override
            public Flux<Tenant> findTenants() {
                return source.findTenants();
            }
        };
    }

    /** Le contexte ai (ADR 0080) : lecture seule, comme les autres. */
    @Bean
    public graal.systems.ai.adapter.TenantRegistryAdapter aiTenantRegistryBridge() {
        return source::findTenantById;
    }

    /** Seul des huit a porter {@code createTenant} : le support cree un locataire a l'inscription. */
    @Bean
    public graal.systems.support.adapter.TenantRegistryAdapter supportTenantRegistryBridge() {
        return new graal.systems.support.adapter.TenantRegistryAdapter() {
            @Override
            public Mono<Tenant> findTenantById(String id) {
                return source.findTenantById(id);
            }

            @Override
            public Flux<Tenant> findTenants() {
                return source.findTenants();
            }

            @Override
            public Mono<Tenant> createTenant(Tenant tenant) {
                return source.createTenant(tenant);
            }
        };
    }
}
