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

import graal.systems.core.Metadata;
import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.domain.Persistable;

import javax.money.MonetaryAmount;
import java.io.Serializable;
import java.time.Instant;

@Data
public class Transaction implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;
    /**
     * Represent the instant of the creation of this payment history.
     */
    private Instant created;
    private Instant updated;

    private MonetaryAmount total;
    private String invoiceId;

    // scheduled (internal) > commited (pushed to remote payment gateway) > accepted (created on the remote payment gateway > (succeeded | failed)
    private String status;
    // payment, refund...
    private String type;
    private String provider;
    private String remoteTransactionId;
    private String paymentMethodId;
    private String infos;
    /**
     * The reference to put in the bank transfer label (the invoice number), or the mandate reference
     * for a SEPA direct debit, with the manual provider (L01, 2026-10-10).
     */
    private String paymentReference;
    /** The tenant of the transaction (reads that cross tenants: SEPA file). */
    private String tenantId;
    private String initiator;

    private Metadata metadata;

    @Transient
    public boolean isNew() {
        return true;
    }

}
