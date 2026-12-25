/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

package graal.systems.app.bridge;

import graal.systems.app.modules.RuntimeCondition;
import graal.systems.iam.port.PersonalTokenInputPort;
import graal.systems.system.adapter.SqlEndpointAuthenticator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Mono;

/** The password of the SQL endpoint of the lake is a personal token of the {@code lake:query} scope (ADR 0138). */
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
}
