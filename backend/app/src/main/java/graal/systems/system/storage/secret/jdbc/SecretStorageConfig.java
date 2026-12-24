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
// ADR 0095: the tenant's secret vault = the table (here) AND the external vaults (Azure Key Vault, HashiCorp
// Vault, AWS Secrets Manager), under the same graal.system.jdbc-secret-storage flag.
@ComponentScan(basePackageClasses = {SecretStorageConfig.class, graal.systems.system.storage.secret.external.ExternalSecretStoreAdapters.class},
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class))
public class SecretStorageConfig {

}
