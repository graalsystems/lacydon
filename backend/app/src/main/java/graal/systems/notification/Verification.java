package graal.systems.notification;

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
import org.springframework.data.annotation.Id;

import java.time.Instant;

@Data
public class Verification {
    @Id
    private String id;
    private VerificationType type;
    private String value;
    private boolean verified;
    private String code;
    private int remainingAttempts;
    private Instant created;
}

