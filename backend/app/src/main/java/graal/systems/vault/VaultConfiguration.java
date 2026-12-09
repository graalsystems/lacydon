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
     * Le coffre des secrets des locataires (ADR 0015). Le nom du module est historique : il
     * portait l'adaptateur Vault, retiré le 2026-10-27 (ADR 0095) ; il porte le port et le chiffrement
     * en base. Le coffre EXTERNE d'un locataire (Azure Key Vault, HashiCorp Vault, AWS Secrets Manager)
     * vit dans le contexte system ({@code TenantSecretValues}) et ne prend que les valeurs de {@code /secrets}.
     *
     * <p>{@code graal.secrets.salt-key} vient de {@code GRAAL_SECRETS_SALT_KEY} SANS defaut utile :
     * le constructeur du magasin chiffre refuse un sel absent, court ou egal a la sentinelle
     * Infisical, et le contexte ne demarre pas. C'est voulu (« un sel absent ne doit jamais
     * produire un chiffrement faible ni un demarrage silencieux »). Mesure sur l'image le
     * 2026-09-25 : sans la variable, le conteneur s'arrete sur
     * {@code IllegalStateException: GRAAL_SECRETS_SALT_KEY est absent : graal-api refuse de demarrer}.</p>
     */
    @Bean
    public TenantSecretStore tenantSecretStore(@Value("${graal.secrets.salt-key:}") String saltKey,
                                               @Value("${graal.secrets.previous-salt-keys:}") String previousSaltKeys) {
        // ADR 0039 (2026-10-10) : la racine COURANTE scelle, les PRECEDENTES (separees par des virgules)
        // n'ouvrent que ce qui a ete scelle avant, le temps que la rotation reprenne chaque valeur.
        java.util.List<String> previous = java.util.Arrays.stream(previousSaltKeys == null ? new String[0] : previousSaltKeys.split(","))
                .map(String::trim).filter(v -> !v.isEmpty()).toList();
        return new RoutingTenantSecretStore(new EncryptedMetadataTenantSecretStore(saltKey, previous));
    }

}
