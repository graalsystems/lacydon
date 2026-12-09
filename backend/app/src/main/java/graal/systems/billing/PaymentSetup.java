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
 * Ce que la console reçoit pour enregistrer un moyen de paiement ({@code POST /stripe/create-setup-intent},
 * schéma {@code PaymentSetup}). Stripe : le {@code client_secret} d'un SetupIntent, confirmé par
 * Stripe.js. Manuel : la référence unique de mandat (RUM) à signer, renvoyée comme
 * {@code remote_payment_method_id} d'un moyen de paiement {@code sepa}.
 */
@Data
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class PaymentSetup {
    private String provider;
    @JsonProperty("client_secret")
    private String clientSecret;
    @JsonProperty("mandate_reference")
    private String mandateReference;
    @JsonProperty("sepa_creditor_identifier")
    private String sepaCreditorIdentifier;
    @JsonProperty("sepa_creditor_name")
    private String sepaCreditorName;
}
