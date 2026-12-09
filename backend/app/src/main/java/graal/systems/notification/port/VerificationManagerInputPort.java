package graal.systems.notification.port;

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

import graal.systems.notification.VerificationStatus;
import graal.systems.notification.VerificationType;
import reactor.core.publisher.Mono;

public interface VerificationManagerInputPort {

    Mono<Void> createVerification(VerificationType type, String value);

//    Mono<Void> updateVerification(VerificationType type, String value);

    Mono<VerificationStatus> findVerificationByCode(VerificationType type, String value, String code);
}
