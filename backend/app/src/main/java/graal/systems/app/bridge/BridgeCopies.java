package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Details;
import graal.systems.core.PaymentMethod;
import org.springframework.beans.BeanUtils;

/**
 * Copies of the objects that a bridge PASSES to the neighboring domain.
 *
 * <h2>Why copy</h2>
 * <p>Over HTTP, the callee received a copy: the request body was serialized on one side,
 * deserialized on the other. What it then modified never came back to the caller. In memory,
 * it is the SAME object — and several target handlers write into what they receive:</p>
 * <ul>
 *   <li>{@code UserManager.createUser} sets {@code id}, {@code created}, {@code updated}, then
 *       replaces the password with asterisks;</li>
 *   <li>{@code PaymentMethodManager.createPaymentMethod} sets {@code id}, {@code favorite},
 *       {@code provider}, and writes {@code expire} and {@code amount} INTO the trial details;</li>
 *   <li>{@code UsageManager.createUsage} sets {@code id} and {@code created}.</li>
 * </ul>
 * <p>The second case is not theoretical: support passes the payment method of the sign-up
 * ticket, then closes that same ticket and writes it to the database. Without a copy, the ticket would be
 * saved with the expiry date and the amount of the trial that billing has just written into it.</p>
 *
 * <p>Shallow copy through the accessors ({@link BeanUtils#copyProperties}), plus a copy of the
 * details of a payment method, the only nested objects that a target handler modifies.</p>
 */
final class BridgeCopies {

    private BridgeCopies() {
    }

    /** Shallow copy of an object with a no-argument constructor; {@code null} stays {@code null}. */
    static <T> T copy(T source) {
        if (source == null) {
            return null;
        }
        @SuppressWarnings("unchecked")
        T target = (T) BeanUtils.instantiateClass(source.getClass());
        BeanUtils.copyProperties(source, target);
        return target;
    }

    /** Copy of a payment method, details included. */
    static PaymentMethod copy(PaymentMethod source) {
        if (source == null) {
            return null;
        }
        PaymentMethod target = new PaymentMethod();
        BeanUtils.copyProperties(source, target);
        Details details = source.getDetails();
        target.setDetails(details == null ? null : copy(details));
        return target;
    }
}
