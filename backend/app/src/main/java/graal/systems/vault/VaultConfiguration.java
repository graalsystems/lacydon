package graal.systems.vault;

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

import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.secrets.EncryptedMetadataTenantSecretStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Configuration;


@Configuration
@ComponentScan(basePackageClasses = VaultConfiguration.class,
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class))
public class VaultConfiguration {
    /**
     * The vault for tenant secrets (ADR 0015). The module's name is historical: it
     * carried the Vault adapter, removed on 2026-10-27 (ADR 0095); it carries the port and the
     * in-database encryption. A tenant's EXTERNAL vault (Azure Key Vault, HashiCorp Vault, AWS Secrets Manager)
     * lives in the system context ({@code TenantSecretValues}) and only takes the values of {@code /secrets}.
     *
     * <p>{@code graal.secrets.salt-key} comes from {@code GRAAL_SECRETS_SALT_KEY} WITHOUT a useful default:
     * the constructor of the encrypted store refuses a salt that is absent, short or equal to the Infisical
     * sentinel, and the context does not start. This is intended ("an absent salt must never
     * produce weak encryption or a silent start-up"). Measured on the image on
     * 2026-09-25: without the variable, the container stops on
     * {@code IllegalStateException: GRAAL_SECRETS_SALT_KEY is missing: graal-api refuses to start}.</p>
     */
    @Bean
    public TenantSecretStore tenantSecretStore(@Value("${graal.secrets.salt-key:}") String saltKey,
                                               @Value("${graal.secrets.previous-salt-keys:}") String previousSaltKeys) {
        // ADR 0039 (2026-10-10): the CURRENT root seals, the PREVIOUS ones (comma-separated)
        // only open what was sealed before, while the rotation goes back over each value.
        return new RoutingTenantSecretStore(new EncryptedMetadataTenantSecretStore(saltKey, previousRoots(previousSaltKeys)));
    }

    /** {@code GRAAL_SECRETS_PREVIOUS_SALT_KEYS}, comma-separated. */
    public static java.util.List<String> previousRoots(String previousSaltKeys) {
        return java.util.Arrays.stream(previousSaltKeys == null ? new String[0] : previousSaltKeys.split(","))
                .map(String::trim).filter(v -> !v.isEmpty()).toList();
    }

}
