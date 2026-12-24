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
     * The billing model of the deployment (ADR 0089): {@code saas} or {@code self-hosted} (default). Declared HERE,
     * in the billing configuration imported without a flag, so as to be read at startup whatever the flags
     * of the domain, storage and routes: an unknown value always stops startup, naming it.
     */
    @Bean
    public BillingMode billingMode(@Value("${" + BillingMode.PROPERTY + ":self-hosted}") String mode) {
        BillingMode parsed = BillingMode.parse(mode);
        log.info("Billing model: {} ({})", parsed,
                parsed.isSaas() ? "usage-based billing by the vendor, automatic monthly invoices"
                        : "internal chargeback; the vendor's invoices, payments and Stripe answer 501 feature_disabled");
        return parsed;
    }
}
