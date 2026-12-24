package graal.systems.billing;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * An event from a payment provider (Stripe webhook), translated into the terms of the domain.
 *
 * @param type                what happened
 * @param tenantId            the tenant, read from the metadata that graal-api put on the object
 * @param remoteTransactionId the id of the object at the provider (PaymentIntent)
 * @param detail              a failure message from the provider, if any
 */
public record PaymentEvent(Type type, String tenantId, String remoteTransactionId, String detail) {

    public enum Type {
        PAYMENT_SUCCEEDED,
        PAYMENT_FAILED,
        /** An event that graal-api does not process: acknowledged with 200, nothing written. */
        IGNORED
    }

    public static PaymentEvent ignored() {
        return new PaymentEvent(Type.IGNORED, null, null, null);
    }
}
