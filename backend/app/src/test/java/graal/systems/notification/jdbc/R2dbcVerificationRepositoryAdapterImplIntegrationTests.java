package graal.systems.notification.jdbc;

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


import org.springframework.test.context.ActiveProfiles;
import com.ninja_squad.dbsetup.DbSetup;
import com.ninja_squad.dbsetup.DbSetupTracker;
import com.ninja_squad.dbsetup.destination.Destination;
import com.ninja_squad.dbsetup.operation.CompositeOperation;
import graal.systems.notification.Verification;
import graal.systems.notification.VerificationType;
import graal.systems.notification.adapter.VerificationRepositoryAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static com.ninja_squad.dbsetup.Operations.deleteAllFrom;
import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("jdbc-notification-test")
@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = RepositoryTestConfiguration.class)
public class R2dbcVerificationRepositoryAdapterImplIntegrationTests {

    private static DbSetupTracker TRACKER = new DbSetupTracker();

    @Autowired
    private Destination destination;

    @Autowired
    private VerificationRepositoryAdapter verificationRepositoryAdapter;

    @BeforeEach
    public void init() {
        TRACKER.launchIfNecessary(new DbSetup(this.destination, CompositeOperation.sequenceOf(deleteAllFrom("s_notification.verification"))));
    }

    @Test
    public void findVerificationBySignature() {

        // Given
        Verification verification = getVerification();
        this.verificationRepositoryAdapter.createVerification(verification).block();

        // When
        Verification result = this.verificationRepositoryAdapter.findVerificationByCode(verification.getType(), verification.getValue(), verification.getCode()).block();

        // Then
        assertThat(result).isEqualTo(verification);
    }

    @Test
    public void deleteVerificationByVerification() {

        // Given
        Verification verification = getVerification();
        this.verificationRepositoryAdapter.createVerification(verification).block();

        // When
        this.verificationRepositoryAdapter.deleteVerificationByCode(verification.getType(), verification.getValue(), verification.getCode()).block();
        Verification result = this.verificationRepositoryAdapter.findVerificationByCode(verification.getType(), verification.getValue(), verification.getCode()).block();

        // Then
        assertThat(result).isNull();
    }

    private Verification getVerification() {
        Verification verification = new Verification();
        verification.setId("id-1");
        verification.setCode("I identify as a signature");
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        verification.setCreated(now);
        verification.setVerified(false);
        verification.setType(VerificationType.MAIL);
        verification.setValue("mail@mail.com");
        verification.setRemainingAttempts(4);
        return verification;
    }
}
