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
 * The firewall of the security chain: Spring Security's, strict everywhere, EXCEPT for the encoded {@code /}
 * ({@code %2F}, {@code %2F%2F}) under {@code /api/v1/layers/}.
 *
 * <p>The catalog names its databases and tables by their names, and the {@code lineage} layer names them like
 * OpenLineage: {@code postgres://host:5432}, {@code s3://bucket}, {@code curated/conso}. The console places
 * them, encoded, in ONE path segment ({@code /layers/lineage/databases/postgres%3A%2F%2F…}). Spring Security 7's
 * default firewall refused these requests with a 400 without a body, before authentication: no database of the
 * {@code lineage} layer could be opened in prod (2026-11-08). The catalog routes read their path variables
 * DECODED and relay nothing: a {@code %2F} stays in its segment there.</p>
 *
 * <p>Everywhere else (MLflow, Iceberg, workspace relays), {@code %2F} stays refused: a relay that
 * decodes the path would turn it into a traversal ({@code ..%2F..}). The encoded dot ({@code %2e}) stays refused
 * everywhere, catalog included.</p>
 *
 * <p>EXACT return type in {@link GraalSecurityConfig#serverWebExchangeFirewall()}: Spring AOT only sees
 * the declared type.</p>
 */
public final class CatalogPathFirewall implements ServerWebExchangeFirewall {

    /** The only prefix where a free name (database, table, field) goes into a path segment. */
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
