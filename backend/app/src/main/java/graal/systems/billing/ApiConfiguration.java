package graal.systems.billing;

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

import lombok.extern.slf4j.Slf4j;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import jakarta.annotation.PostConstruct;
import java.security.Security;

@Slf4j
@Configuration
public class ApiConfiguration {

    @PostConstruct
    public void init() {
        log.info("Register BouncyCastleProvider");
        if (null == Security.getProvider(BouncyCastleProvider.PROVIDER_NAME)) {
            Security.addProvider(new BouncyCastleProvider());
        }
    }

    /**
     * Le modèle de facturation du déploiement (ADR 0089) : {@code saas} ou {@code self-hosted} (défaut). Déclaré ICI,
     * dans la configuration de billing importée sans drapeau, pour être lu au démarrage quels que soient les drapeaux
     * du domaine, du stockage et des routes : une valeur inconnue arrête toujours le démarrage, en la nommant.
     */
    @Bean
    public BillingMode billingMode(@Value("${" + BillingMode.PROPERTY + ":self-hosted}") String mode) {
        BillingMode parsed = BillingMode.parse(mode);
        log.info("Modèle de facturation : {} ({})", parsed,
                parsed.isSaas() ? "facturation à l'usage par l'éditeur, factures mensuelles automatiques"
                        : "refacturation interne ; factures, paiements et Stripe de l'éditeur en 501 feature_disabled");
        return parsed;
    }
}
