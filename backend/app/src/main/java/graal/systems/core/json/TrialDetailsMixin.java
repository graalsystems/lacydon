package graal.systems.core.json;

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

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonTypeName;
import com.fasterxml.jackson.annotation.JsonView;
import graal.systems.core.Views;

import javax.money.MonetaryAmount;
import java.time.Instant;

@JsonTypeName("trial")
public abstract class TrialDetailsMixin {
    @JsonView(Views.Public.class)
    private MonetaryAmount amount;
    @JsonView(Views.Public.class)
    private Instant expire;
    /** Addition du 2026-11-06 : absente tant qu'elle est nulle (contrat additif, NON_EMPTY). */
    @JsonView(Views.Public.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean unlimited;
}
