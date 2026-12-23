package graal.systems.core.json;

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

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeName;
import com.fasterxml.jackson.annotation.JsonView;
import graal.systems.core.Views;

@JsonTypeName("sepa")
public abstract class SepaDetailsMixin {

    @JsonProperty("iban")
    @JsonView(Views.Public.class)
    private String iban;
    @JsonProperty("country")
    @JsonView(Views.Public.class)
    private String country;
    @JsonProperty("bank_code")
    @JsonView(Views.Public.class)
    private String bankCode;
    @JsonProperty("branch_code")
    @JsonView(Views.Public.class)
    private String branchCode;
    // L01 (2026-10-10): the SEPA mandate declared with the manual provider. NON_EMPTY additions (ADR 0014).
    @JsonProperty("holder_name")
    @JsonView(Views.Public.class)
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private String holderName;
    @JsonProperty("mandate_reference")
    @JsonView(Views.Public.class)
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private String mandateReference;
    @JsonProperty("mandate_signed_at")
    @JsonView(Views.Public.class)
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private java.time.Instant mandateSignedAt;
}
