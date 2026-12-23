package graal.systems.system.keycloak;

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
 * F9.11 (2026-10-10): the adapter for the login theme of a tenant's realm, imported under the
 * flag of the domain that uses it ({@code graal.system.domain.enabled}, {@code WorkloadsModule}).
 */
@Configuration(proxyBeanMethods = false)
@Import({KeycloakRealmThemeAdapter.class, KeycloakKerberosUserDirectoryAdapter.class})
public class KeycloakThemeConfig {
}
