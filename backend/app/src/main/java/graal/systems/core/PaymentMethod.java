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
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;

@Data
public class PaymentMethod {
    private String id;
    private String provider;
    private String status;
    private Boolean favorite;
    private String remotePaymentMethodId;
    private Details details;
    private Instant created;
    private Instant updated;
    private Metadata metadata;
}
