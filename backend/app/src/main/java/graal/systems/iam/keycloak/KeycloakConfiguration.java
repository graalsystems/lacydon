package graal.systems.iam.keycloak;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.iam.adapter.*;
import org.jboss.resteasy.client.jaxrs.ResteasyClient;
import org.jboss.resteasy.client.jaxrs.ResteasyClientBuilder;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.KeycloakBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Configuration;

import jakarta.ws.rs.client.ClientBuilder;

@Configuration
@ComponentScan(basePackageClasses = KeycloakConfiguration.class,
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class))
public class KeycloakConfiguration {

    // S3+: SERVER-TO-SERVER URL (cf. CoreBeans.keycloakAdminClient), not the public URL.
    @Value("${keycloak.backchannel-endpoint}")
    private String authUrl;

    @Value("${keycloak.admin.client-id}")
    private String adminClientId;

    @Value("${keycloak.admin.realm}")
    private String masterRealm;

    @Value("${keycloak.admin.username}")
    private String username;

    @Value("${keycloak.admin.password}")
    private String password;

    // S2: canonical definition in graal.systems.app.CoreBeans (imported first).
    @Bean
    @ConditionalOnMissingBean
    public Keycloak keycloakAdminClient() {
        return KeycloakBuilder.builder()
                .serverUrl(this.authUrl)
                .realm(this.masterRealm)
                .username(this.username)
                .password(this.password)
                .clientId(this.adminClientId)
                .resteasyClient(resteasyClient())
                .build();
    }

    @Bean
    @ConditionalOnMissingBean
    public ResteasyClient resteasyClient() {
        // RESTEasy 6 (imposed by keycloak-admin-client 26): ResteasyClientBuilder became
        // abstract, "new ResteasyClientBuilder()" no longer compiles. We go through the standard
        // Jakarta REST factory, which resolves the RESTEasy implementation through the ServiceLoader
        // (META-INF/services/jakarta.ws.rs.client.ClientBuilder of the resteasy-client jar).
        // TLS verification active (JVM truststore): see CoreBeans#resteasyClient.
        return ((ResteasyClientBuilder) ClientBuilder.newBuilder())
                .connectionPoolSize(20)
                .build();
    }

}
