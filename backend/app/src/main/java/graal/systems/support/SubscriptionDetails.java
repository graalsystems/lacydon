package graal.systems.support;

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

import graal.systems.core.Company;
import graal.systems.core.Contact;
import graal.systems.core.PaymentMethod;
import lombok.Data;

@Data
public class SubscriptionDetails extends Details {
    private Company company;
    private Contact contact;
    private String supportPlan;
    private PaymentMethod paymentMethod;
}
