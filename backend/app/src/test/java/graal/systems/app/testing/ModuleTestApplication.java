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
 * The {@code TestApplication} of a former module, in the context it had before the merge (C8).
 *
 * <p>Merged into {@code app}, the handler tests of the former modules see the whole classpath of the
 * application, including {@code spring-boot-security} and the OAuth2 resource server that no
 * {@code rest-api} module had (measured on 2026-09-28 on the poms from before the merge). Their
 * auto-configuration closed every route: 401, and 403 on writes (CSRF). These tests are about
 * the handlers; the API's security is that of {@code GraalSecurityConfig}, covered by the
 * guards of the full context. This annotation therefore excludes the security auto-configurations, and
 * nothing else.</p>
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
