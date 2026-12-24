package graal.systems.notification.domain;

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

import graal.systems.core.date.InstantFactory;
import graal.systems.notification.*;
import graal.systems.notification.adapter.VerificationRepositoryAdapter;
import graal.systems.notification.port.VerificationManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class VerificationManager implements VerificationManagerInputPort {

    private final MessageManager messageManagerInputPort;
    private final VerificationRepositoryAdapter verificationRepositoryAdapter;
    private final InstantFactory instantFactory;
    private final MailUtils mailUtils;

    @Override
    public Mono<Void> createVerification(VerificationType type, String value) {
        if (!type.equals(VerificationType.MAIL)) {
            return Mono.error(StandardErrorCodes.UNKNOWN.wrapAsException());
        }

        return this.mailUtils.checkEmailAddress(value)
                .flatMap(b -> {

                    if (!b) {
                        return Mono.error(StandardErrorCodes.INVALID_EMAIL.wrapAsException(value));
                    }

                    Verification verification = new Verification();
                    verification.setCreated(this.instantFactory.now());
                    verification.setVerified(false);
                    verification.setValue(value);
                    verification.setType(type);
                    verification.setRemainingAttempts(4);

                    String sixDigitsCode = generateRandomSixDigitsCode();
                    verification.setCode(sixDigitsCode);

                    Message message = new Message();
                    message.setFrom("no-reply@graal.systems");
                    message.setTo("mail:" + value);
                    message.setSubject("Your verification code");
                    message.setBody("template:register");
                    message.setVars(Map.of("code", sixDigitsCode));

                    return this.verificationRepositoryAdapter.deleteVerification(type, value)
                            .then(this.verificationRepositoryAdapter.createVerification(verification))
                            .then(this.messageManagerInputPort.internalSendMessage(message, Optional.empty(), true).then());
                });
    }

    private String generateRandomSixDigitsCode() {
        Random random = new SecureRandom();
        String sixNumberCode = IntStream.range(0, 6).mapToObj(i -> String.valueOf(random.nextInt(10))).collect(Collectors.joining());
        return sixNumberCode;
    }

//    @Override
//    public Mono<Void> updateVerification(VerificationType type, String value) {
//        if (!type.equals(VerificationType.MAIL)) {
//            return Mono.error(StandardErrorCodes.UNKNOWN.wrapAsException());
//        }
//
//        return this.verificationRepositoryAdapter.findVerificationByTypeAndValue(type, value)
//                .flatMap(v -> {
//                    String sixDigitsCode = generateRandowSixDigitsCode();
//                    return this.verificationRepositoryAdapter.updateCodeByTypeAndValue(type, value, sixDigitsCode);
//                })
//                .switchIfEmpty(Mono.error(StandardErrorCodes.UNKNOWN.wrapAsException()));
//    }


    @Override
    public Mono<VerificationStatus> findVerificationByCode(VerificationType type, String value, String code) {
        if (!type.equals(VerificationType.MAIL)) {
            return Mono.error(StandardErrorCodes.UNKNOWN.wrapAsException());
        }
        Mono<Verification> verification = this.verificationRepositoryAdapter.findVerificationByTypeAndValue(type, value);
        return verification
                .flatMap(e -> {

                    // Out of attempts: the code is dead, the right one included.
                    if (e.getRemainingAttempts() <= 0) {
                        return Mono.just(VerificationStatus.UPPER_LIMIT);
                    }
                    // Check value
                    if (!e.getCode().equals(code)) {
                        return this.verificationRepositoryAdapter.decrementRemainingAttempts(type, value)
                                .thenReturn(e.getRemainingAttempts() < 2 ? VerificationStatus.UPPER_LIMIT : VerificationStatus.WRONG);
                    }

                    // Check if expired (more than 20 minutes)
                    long minutes = Duration.between(e.getCreated(), this.instantFactory.now()).toMinutes();
                    if (minutes > 20) {
                        return this.verificationRepositoryAdapter.deleteVerificationByCode(type, value, code)
                                .thenReturn(VerificationStatus.EXPIRED);
                    }

                    return this.verificationRepositoryAdapter.deleteVerificationByCode(type, value, code)
                            .thenReturn(VerificationStatus.SUCCESS);
                })
                .switchIfEmpty(Mono.just(VerificationStatus.NOT_FOUND));
    }
}
