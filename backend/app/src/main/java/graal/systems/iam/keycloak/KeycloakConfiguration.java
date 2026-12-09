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

    // S3+ : URL de SERVEUR A SERVEUR (cf. CoreBeans.keycloakAdminClient), pas l'URL publique.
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

    // S2 : definition canonique dans graal.systems.app.CoreBeans (importe en premier).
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
        // RESTEasy 6 (impose par keycloak-admin-client 26) : ResteasyClientBuilder est devenu
        // abstrait, « new ResteasyClientBuilder() » ne compile plus. On passe par la fabrique
        // standard Jakarta REST, qui resout l'implementation RESTEasy via le ServiceLoader
        // (META-INF/services/jakarta.ws.rs.client.ClientBuilder du jar resteasy-client).
        // Verification TLS active (truststore de la JVM) : voir CoreBeans#resteasyClient.
        return ((ResteasyClientBuilder) ClientBuilder.newBuilder())
                .connectionPoolSize(20)
                .build();
    }

}
