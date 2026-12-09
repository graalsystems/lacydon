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
import graal.systems.core.ProductType;
import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.domain.Persistable;

import javax.money.MonetaryAmount;
import java.io.Serializable;
import java.math.BigDecimal;

@Data
public class InvoiceItem implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;

    // Total price
    private MonetaryAmount total;

    // Unit price
    private MonetaryAmount price;

    private ProductType productType;

    private String productReference;

    private BigDecimal quantity;

    private Metadata metadata;

    @Transient
    public boolean isNew() {
        return true;
    }

}
