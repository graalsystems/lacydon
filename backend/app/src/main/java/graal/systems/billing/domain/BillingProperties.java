package graal.systems.billing.domain;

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

import graal.systems.core.Bank;
import graal.systems.core.Company;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The invoice issuer and its payment details ({@code graal.billing.*}, lot L01 of
 * 2026-10-10). The prefix was {@code billing}: nothing set it, neither {@code application.yml} nor the
 * chart, and the invoice from the old template came out without an issuer. The values come from
 * {@code GRAAL_BILLING_ISSUER_*}, {@code GRAAL_BILLING_BANK_*} and
 * {@code GRAAL_BILLING_SEPA_CREDITOR_IDENTIFIER}; when empty, the invoice and the console say so
 * ("à demander à l'émetteur") instead of making something up.
 */
@Data
@ConfigurationProperties("graal.billing")
public class BillingProperties {
    /** The issuer: company name, address, VAT number. */
    private Company us = new Company();
    /** The issuer's account to which an invoice is paid by bank transfer (manual provider). */
    private Bank bank = new Bank();
    /** The issuer's SEPA creditor identifier (ICS), printed on mandates. */
    private String sepaCreditorIdentifier;
    /** The issuer's SIREN (9 digits), required by French electronic invoicing (BR-FR-10, ADR 0038). */
    private String issuerSiren;
    /** The issuer's electronic address (BT-34). */
    private String issuerEmail;
    /** The PDF invoice signing key provided by the operator (ADR 0038); empty: graal generates one. */
    private Signing signing = new Signing();

    @Data
    public static class Signing {
        /** A base64 PKCS#12 (vault secret). */
        private String keystore;
        private String keystorePassword;

        @Override
        public String toString() {
            return "Signing[keystore=" + (keystore == null || keystore.isBlank() ? "absent" : "present") + "]";
        }
    }

    /** The creditor name: the issuer's company name, or nothing. */
    public String creditorName() {
        return this.us == null ? null : org.apache.commons.lang3.StringUtils.trimToNull(this.us.getName());
    }

    /** The account to which an invoice is paid by bank transfer; the beneficiary is the issuer. */
    public graal.systems.billing.BankTransferCoordinates toBankTransfer() {
        if (this.bank == null) {
            return new graal.systems.billing.BankTransferCoordinates(creditorName(), null, null);
        }
        return new graal.systems.billing.BankTransferCoordinates(creditorName(),
                org.apache.commons.lang3.StringUtils.trimToNull(this.bank.getIban()),
                org.apache.commons.lang3.StringUtils.trimToNull(this.bank.getBic()));
    }
}
