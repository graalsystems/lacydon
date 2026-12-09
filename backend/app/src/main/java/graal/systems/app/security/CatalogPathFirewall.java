package graal.systems.app.security;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.security.web.server.firewall.ServerWebExchangeFirewall;
import org.springframework.security.web.server.firewall.StrictServerWebExchangeFirewall;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Le pare-feu de la chaîne de sécurité : celui de Spring Security, strict partout, SAUF le {@code /} encodé
 * ({@code %2F}, {@code %2F%2F}) sous {@code /api/v1/layers/}.
 *
 * <p>Le catalogue nomme ses bases et ses tables par leur nom, et la couche {@code lineage} les nomme comme
 * OpenLineage : {@code postgres://hôte:5432}, {@code s3://bucket}, {@code curated/conso}. La console les place,
 * encodés, dans UN segment du chemin ({@code /layers/lineage/databases/postgres%3A%2F%2F…}). Le pare-feu par défaut
 * de Spring Security 7 refusait ces requêtes en 400 sans corps, avant l'authentification : aucune base de la couche
 * {@code lineage} ne s'ouvrait en prod (2026-11-08). Les routes du catalogue lisent leurs variables de chemin
 * DÉCODÉES et ne relaient rien : un {@code %2F} y reste dans son segment.</p>
 *
 * <p>Partout ailleurs (relais MLflow, Iceberg, espaces de travail), le {@code %2F} reste refusé : un relais qui
 * décode le chemin en ferait une traversée ({@code ..%2F..}). Le point encodé ({@code %2e}) reste refusé partout,
 * catalogue compris.</p>
 *
 * <p>Type de retour EXACT dans {@link GraalSecurityConfig#serverWebExchangeFirewall()} : l'AOT de Spring ne voit
 * que le type déclaré.</p>
 */
public final class CatalogPathFirewall implements ServerWebExchangeFirewall {

    /** Le seul préfixe où un nom libre (base, table, champ) va dans un segment du chemin. */
    static final String CATALOG_PREFIX = "/api/v1/layers/";

    private final StrictServerWebExchangeFirewall strict = new StrictServerWebExchangeFirewall();
    private final StrictServerWebExchangeFirewall catalog = new StrictServerWebExchangeFirewall();

    public CatalogPathFirewall() {
        this.catalog.setAllowUrlEncodedSlash(true);
        this.catalog.setAllowUrlEncodedDoubleSlash(true);
    }

    @Override
    public Mono<ServerWebExchange> getFirewalledExchange(ServerWebExchange exchange) {
        String raw = exchange.getRequest().getURI().getRawPath();
        return (raw != null && raw.startsWith(CATALOG_PREFIX) ? this.catalog : this.strict).getFirewalledExchange(exchange);
    }
}
