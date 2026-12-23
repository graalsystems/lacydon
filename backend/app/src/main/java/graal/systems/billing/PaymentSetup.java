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
 * What the console receives to register a payment method ({@code POST /stripe/create-setup-intent},
 * schema {@code PaymentSetup}). Stripe: the {@code client_secret} of a SetupIntent, confirmed by
 * Stripe.js. Manual: the unique mandate reference (RUM) to sign, sent back as the
 * {@code remote_payment_method_id} of a {@code sepa} payment method.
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
