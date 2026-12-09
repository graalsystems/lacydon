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
public class Invoice implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;
    /**
     * Represent the instant of the creation of this invoice.
     */
    private Instant created;
    private Instant updated;

    private Instant startPeriod;
    private Instant endPeriod;
    private Instant daysUntilDue;

    private MonetaryAmount total;
    private MonetaryAmount subTotal;
    private MonetaryAmount taxesTotal;

    // PAID, UNPAID, CANCELLED
    private String status;

    private String tenantId;
    /** {@value #INVOICE} ou {@value #CREDIT_NOTE} (L01 vague 2, ADR 0038). */
    private String kind = INVOICE;
    /** Sur un avoir : la facture qu'il annule. */
    private String creditedInvoiceId;
    /** Sur une facture annulée : son avoir. */
    private String creditNoteId;
    /** Sur un avoir, au rendu seulement : la date d'émission de la facture annulée (BT-26). Non persisté. */
    @Transient
    private transient Instant creditedInvoiceIssuedAt;

    public static final String INVOICE = "invoice";
    public static final String CREDIT_NOTE = "credit_note";

    @Transient
    public boolean isCreditNote() {
        return CREDIT_NOTE.equals(this.kind);
    }
    private Metadata metadata;

    @Transient
    public boolean isNew() {
        return true;
    }

}
