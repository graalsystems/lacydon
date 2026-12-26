/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

package graal.systems.app.bridge;

import graal.systems.app.audit.AuditActionWebFilter;
import graal.systems.app.modules.RuntimeCondition;
import graal.systems.iam.port.PersonalTokenInputPort;
import graal.systems.system.adapter.SqlEndpointAuthenticator;
import graal.systems.system.adapter.SqlEndpointJournal;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * The password of the SQL endpoint of the lake is a personal token of the {@code lake:query} scope (ADR 0138). Without
 * personal tokens nothing can authenticate there: the endpoint then does not start, instead of refusing every password.
 */
@Configuration(proxyBeanMethods = false)
@RuntimeCondition(name = "graal.personal-tokens.enabled")
public class LakeSqlBridges {

    public static final String SCOPE = "lake:query";

    @Bean
    public SqlEndpointAuthenticator sqlEndpointAuthenticator(ObjectProvider<PersonalTokenInputPort> tokens) {
        return password -> Mono.defer(() -> {
            PersonalTokenInputPort port = tokens.getIfAvailable();
            return port == null ? Mono.empty()
                    : port.authenticate(password, SCOPE).map(holder -> new SqlEndpointAuthenticator.Caller(
                    holder.tenant(), holder.userId(), holder.authentication(), holder.until()));
        });
    }

    /** A query of a BI tool is in the action log, where a query of the console already is. */
    @Bean
    public SqlEndpointJournal sqlEndpointJournal(AuditActionWebFilter actions) {
        return new SqlEndpointJournal() {
            @Override
            public Mono<Void> taken(ServerWebExchange exchange, SqlEndpointAuthenticator.Caller caller,
                                    String dataWarehouseId, String queryId) {
                return actions.lakeQuery(exchange, caller.authentication(), dataWarehouseId, queryId);
            }

            @Override
            public Mono<Void> refused(ServerWebExchange exchange, SqlEndpointAuthenticator.Caller caller,
                                      String dataWarehouseId, String queryId) {
                return actions.lakeQueryRefused(exchange, caller.authentication(), dataWarehouseId, queryId);
            }
        };
    }
}
