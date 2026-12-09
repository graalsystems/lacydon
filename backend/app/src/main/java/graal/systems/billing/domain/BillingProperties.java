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
 * L'émetteur des factures et ses coordonnées de paiement ({@code graal.billing.*}, lot L01 du
 * 2026-10-10). Le préfixe était {@code billing} : rien ne le posait, ni {@code application.yml} ni le
 * chart, et la facture de l'ancien gabarit sortait sans émetteur. Les valeurs viennent de
 * {@code GRAAL_BILLING_ISSUER_*}, {@code GRAAL_BILLING_BANK_*} et
 * {@code GRAAL_BILLING_SEPA_CREDITOR_IDENTIFIER} ; vides, la facture et la console le disent
 * (« coordonnées à demander à l'opérateur ») au lieu d'inventer.
 */
@Data
@ConfigurationProperties("graal.billing")
public class BillingProperties {
    /** L'émetteur : raison sociale, adresse, numéro de TVA. */
    private Company us = new Company();
    /** Le compte de l'émetteur où virer une facture (fournisseur manuel). */
    private Bank bank = new Bank();
    /** L'identifiant créancier SEPA (ICS) de l'émetteur, imprimé sur les mandats. */
    private String sepaCreditorIdentifier;
    /** Le SIREN de l'émetteur (9 chiffres), exigé par la facturation électronique française (BR-FR-10, ADR 0038). */
    private String issuerSiren;
    /** L'adresse électronique de l'émetteur (BT-34). */
    private String issuerEmail;
    /** La clé de signature des factures PDF fournie par l'opérateur (ADR 0038) ; vide : graal en génère une. */
    private Signing signing = new Signing();

    @Data
    public static class Signing {
        /** Un PKCS#12 en base64 (secret du coffre). */
        private String keystore;
        private String keystorePassword;

        @Override
        public String toString() {
            return "Signing[keystore=" + (keystore == null || keystore.isBlank() ? "absent" : "present") + "]";
        }
    }

    /** Le nom du créancier : la raison sociale de l'émetteur, ou rien. */
    public String creditorName() {
        return this.us == null ? null : org.apache.commons.lang3.StringUtils.trimToNull(this.us.getName());
    }

    /** Le compte où virer une facture ; le bénéficiaire est l'émetteur. */
    public graal.systems.billing.BankTransferCoordinates toBankTransfer() {
        if (this.bank == null) {
            return new graal.systems.billing.BankTransferCoordinates(creditorName(), null, null);
        }
        return new graal.systems.billing.BankTransferCoordinates(creditorName(),
                org.apache.commons.lang3.StringUtils.trimToNull(this.bank.getIban()),
                org.apache.commons.lang3.StringUtils.trimToNull(this.bank.getBic()));
    }
}
