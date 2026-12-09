package graal.systems.billing;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

/**
 * Le fournisseur de paiement que graal-api utilise, rendu par {@code GET /stripe/public-key}
 * (schéma {@code PaymentProviderConfiguration}, ADR 0036). {@code manual} : aucun service externe,
 * prélèvement SEPA sous un mandat déclaré ou virement aux coordonnées de l'opérateur ;
 * {@code stripe} : quand {@code GRAAL_STRIPE_SECRET_KEY} est posée.
 */
@Data
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class PaymentProviderConfiguration {
    private String provider;
    @JsonProperty("public_key")
    private String publicKey;
    @JsonProperty("bank_transfer")
    private BankTransferCoordinates bankTransfer;
    @JsonProperty("sepa_creditor_identifier")
    private String sepaCreditorIdentifier;
    @JsonProperty("sepa_creditor_name")
    private String sepaCreditorName;
}
