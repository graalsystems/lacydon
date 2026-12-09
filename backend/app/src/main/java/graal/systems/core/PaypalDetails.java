package graal.systems.core;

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

import lombok.Data;

@Data
public class PaypalDetails extends Details {

    /**
     * Owner's email. Values are provided by PayPal directly (if supported) at the time of
     * authorization or settlement. They cannot be set or mutated.
     */
    private String payerEmail;
    /**
     * PayPal account PayerID. This identifier uniquely identifies the PayPal customer.
     */
    private String payerId;
}
