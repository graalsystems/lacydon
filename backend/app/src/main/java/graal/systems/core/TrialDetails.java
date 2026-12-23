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

import javax.money.MonetaryAmount;
import java.time.Instant;

@Data
public class TrialDetails extends Details {
    private Instant expire;
    private MonetaryAmount amount;
    /**
     * A trial WITHOUT end or ceiling (2026-11-06): neither {@link #expire} nor {@link #amount}, always valid. Set
     * and
     * removed by the PLATFORM administrator only ({@code PaymentMethodManager}); {@code null} when the trial
     * is bounded, so that the serialized row of an ordinary trial stays byte for byte what it was before.
     */
    private Boolean unlimited;

    /** True for a trial without end or ceiling (not a bean accessor: Jackson does not serialize it). */
    public boolean withoutLimit() {
        return Boolean.TRUE.equals(this.unlimited);
    }
}
