package graal.systems.billing.json;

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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonView;
import graal.systems.core.Metadata;
import graal.systems.core.Views;

import javax.money.MonetaryAmount;
import java.time.Instant;

public abstract class InvoiceMixin {
    @JsonView(Views.Public.class)
    private String id;
    @JsonView(Views.Public.class)
    @JsonProperty("start_period")
    private Instant startPeriod;
    @JsonView(Views.Public.class)
    @JsonProperty("end_period")
    private Instant endPeriod;
    @JsonView(Views.Public.class)
    private Instant created;
    @JsonView(Views.Public.class)
    private Instant updated;
    @JsonView(Views.Public.class)
    private String status;
    @JsonView(Views.Public.class)
    @JsonProperty("days_until_due")
    private Instant daysUntilDue;
    @JsonView(Views.Public.class)
    private MonetaryAmount total;
    @JsonView(Views.Public.class)
    @JsonProperty("sub_total")
    private MonetaryAmount subTotal;
    @JsonView(Views.Public.class)
    @JsonProperty("taxes_total")
    private MonetaryAmount taxesTotal;
    @JsonView(Views.Internal.class)
    @JsonProperty("tenant_id")
    private String tenantId;
    @JsonView(Views.Internal.class)
    private Metadata metadata;
    // L01 vague 2 (ADR 0038) : credits. Additions NON_EMPTY (ADR 0014).
    @JsonView(Views.Public.class)
    private String kind;
    @JsonView(Views.Public.class)
    @JsonProperty("credited_invoice_id")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private String creditedInvoiceId;
    @JsonView(Views.Public.class)
    @JsonProperty("credit_note_id")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private String creditNoteId;
    @com.fasterxml.jackson.annotation.JsonIgnore
    abstract boolean isCreditNote();
    @JsonIgnore
    private Instant creditedInvoiceIssuedAt;

    @JsonIgnore
    abstract boolean isNew();
}
