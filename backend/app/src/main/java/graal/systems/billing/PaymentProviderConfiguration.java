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
 * The payment provider that graal-api uses, returned by {@code GET /stripe/public-key}
 * (schema {@code PaymentProviderConfiguration}, ADR 0036). {@code manual}: no external service,
 * SEPA direct debit under a declared mandate or bank transfer to the operator's account details;
 * {@code stripe}: when {@code GRAAL_STRIPE_SECRET_KEY} is set.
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
