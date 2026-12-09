package graal.systems.notification.adapter;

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

import graal.systems.notification.Verification;
import graal.systems.notification.VerificationType;
import reactor.core.publisher.Mono;

public interface VerificationRepositoryAdapter {

    Mono<Void> createVerification(Verification verification);

    Mono<Verification> findVerificationByCode(VerificationType type, String value, String code);

    Mono<Verification> findVerificationByTypeAndValue(VerificationType type, String value);

    Mono<Void> deleteVerification(VerificationType type, String value);

    Mono<Void> deleteVerificationByCode(VerificationType type, String value, String code);

    Mono<Void> decrementRemainingAttemptsByCode(VerificationType type, String value, String code);

//    Mono<Void> updateCodeByTypeAndValue(VerificationType type, String value, String code);
}
