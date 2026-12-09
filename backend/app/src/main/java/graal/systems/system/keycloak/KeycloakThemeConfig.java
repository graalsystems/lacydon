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
 * F9.11 (2026-10-10) : l'adaptateur du theme de connexion du realm d'un locataire, importe sous le
 * drapeau du domaine qui s'en sert ({@code graal.system.domain.enabled}, {@code WorkloadsModule}).
 */
@Configuration(proxyBeanMethods = false)
@Import({KeycloakRealmThemeAdapter.class, KeycloakKerberosUserDirectoryAdapter.class})
public class KeycloakThemeConfig {
}
