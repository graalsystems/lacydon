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

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum VerificationStatus {
    NOT_FOUND("NOT_FOUND"),
    SUCCESS("SUCCESS"),
    WRONG("WRONG"),
    EXPIRED("EXPIRED"),
    UPPER_LIMIT("UPPER_LIMIT");

    private final String code;
}
