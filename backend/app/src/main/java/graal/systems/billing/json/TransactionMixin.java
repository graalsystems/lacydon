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

public abstract class TransactionMixin {

    @JsonView(Views.Public.class)
    private String id;
    @JsonView(Views.Public.class)
    private Instant created;
    @JsonView(Views.Public.class)
    private Instant updated;
    @JsonView(Views.Public.class)
    private MonetaryAmount total;
    @JsonView(Views.Public.class)
    @JsonProperty("invoice_id")
    private String invoiceId;
    @JsonView(Views.Public.class)
    private String status;
    @JsonView(Views.Public.class)
    private String provider;
    @JsonView(Views.Internal.class)
    @JsonProperty("remote_transaction_id")
    private String remoteTransactionId;
    @JsonView(Views.Public.class)
    @JsonProperty("payment_method_id")
    private String paymentMethodId;
    @JsonView(Views.Internal.class)
    private String infos;
    @JsonView(Views.Public.class)
    @JsonProperty("payment_reference")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private String paymentReference;
    @JsonView(Views.Public.class)
    private String initiator;
    @JsonView(Views.Internal.class)
    @JsonProperty("tenant_id")
    private String tenantId;
    @JsonView(Views.Internal.class)
    private Metadata metadata;

    @JsonIgnore
    abstract boolean isNew();
}
