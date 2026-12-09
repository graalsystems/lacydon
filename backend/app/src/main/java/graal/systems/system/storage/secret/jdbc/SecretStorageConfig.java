package graal.systems.system.storage.secret.jdbc;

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

import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Configuration;

@Configuration
// ADR 0095 : le coffre des secrets du locataire = la table (ici) ET les coffres externes (Azure Key Vault, HashiCorp
// Vault, AWS Secrets Manager), sous le même drapeau graal.system.jdbc-secret-storage.
@ComponentScan(basePackageClasses = {SecretStorageConfig.class, graal.systems.system.storage.secret.external.ExternalSecretStoreAdapters.class},
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class))
public class SecretStorageConfig {

}
