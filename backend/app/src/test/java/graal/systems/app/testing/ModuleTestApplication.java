package graal.systems.app.testing;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * La {@code TestApplication} d'un ancien module, dans le contexte qu'elle avait avant la fusion (C8).
 *
 * <p>Fusionnes dans {@code app}, les tests de handler des anciens modules voient tout le classpath de
 * l'application, dont {@code spring-boot-security} et le serveur de ressources OAuth2 qu'aucun
 * module {@code rest-api} n'avait (mesure le 2026-09-28 sur les poms d'avant la fusion). Leur
 * auto-configuration fermait chaque route : 401, et 403 sur les ecritures (CSRF). Ces tests portent
 * sur les handlers ; la securite de l'API est celle de {@code GraalSecurityConfig}, couverte par les
 * gardes du contexte complet. Cette annotation exclut donc les auto-configurations de securite, et
 * rien d'autre.</p>
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@SpringBootApplication(excludeName = {
        "org.springframework.boot.security.autoconfigure.ReactiveUserDetailsServiceAutoConfiguration",
        "org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration",
        "org.springframework.boot.security.autoconfigure.web.reactive.ReactiveWebSecurityAutoConfiguration",
        "org.springframework.boot.security.autoconfigure.actuate.web.reactive.ReactiveManagementWebSecurityAutoConfiguration",
        "org.springframework.boot.security.oauth2.server.resource.autoconfigure.reactive.ReactiveOAuth2ResourceServerAutoConfiguration",
        "org.springframework.boot.security.oauth2.server.resource.autoconfigure.web.reactive.ReactiveOAuth2ResourceServerWebSecurityAutoConfiguration"})
public @interface ModuleTestApplication {
}
