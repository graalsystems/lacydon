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

import tools.jackson.databind.ObjectMapper;
import graal.systems.notification.Verification;
import graal.systems.notification.VerificationType;
import graal.systems.notification.adapter.VerificationRepositoryAdapter;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import java.util.function.BiFunction;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcVerificationRepositoryAdapterImpl implements VerificationRepositoryAdapter {

    private final DatabaseClient databaseClient;

    public final BiFunction<Row, RowMetadata, Verification> verificationMapper = (row, meta) -> {
        Verification verification = new Verification();
        verification.setId(row.get("id", String.class));
        verification.setVerified(row.get("verified", Boolean.class));
        verification.setType(VerificationType.valueOf(row.get("type", String.class).toUpperCase(Locale.ROOT)));
        verification.setValue(row.get("value", String.class));
        verification.setCode(row.get("code", String.class));
        verification.setCreated(row.get("created", Instant.class));
        verification.setRemainingAttempts(row.get("remaining_attempts", Integer.class));
        return verification;
    };

    @Getter
    private final ObjectMapper objectMapper;

    @Transactional(readOnly = false)
    @Override
    public Mono<Void> createVerification(Verification verification) {
        verification.setId(verification.getId() == null ? UUID.randomUUID().toString() : verification.getId());
        return this.databaseClient
                .sql("""
                        insert into s_notification.verification (
                            id,
                            verified,
                            type,
                            value,
                            code,
                            remaining_attempts,
                            created
                        ) values (
                            :id,
                            :verified,
                            :type,
                            :value,
                            :code,
                            :remaining_attempts,
                            :created
                        )
                        """)
                .bind("id", verification.getId())
                .bind("verified", verification.isVerified()) // Tenant id for "classic" verification, or linked to admin tenant
                .bind("type", verification.getType().getType().toLowerCase(Locale.ROOT))
                .bind("value", verification.getValue())
                .bind("code", verification.getCode())
                .bind("remaining_attempts", verification.getRemainingAttempts())
                .bind("created", verification.getCreated())
                .then();
    }

//    @Override
//    public Mono<Void> updateCodeByTypeAndValue(VerificationType type, String value, String code) {
//        return null;
//    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Verification> findVerificationByCode(VerificationType type, String value, String code) {
        return this.databaseClient
                .sql("select * from s_notification.verification where type = :type and value = :value and code = :code")
                .bind("code", code)
                .bind("type", type.getType().toLowerCase(Locale.ROOT))
                .bind("value", value)
                .map(this.verificationMapper)
                .one();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Verification> findVerificationByTypeAndValue(VerificationType type, String value) {
        return this.databaseClient
                .sql("select * from s_notification.verification where type = :type and value = :value")
                .bind("type", type.getType().toLowerCase(Locale.ROOT))
                .bind("value", value)
                .map(this.verificationMapper)
                .one();
    }

    @Override
    public Mono<Void> deleteVerification(VerificationType type, String value) {
        return this.databaseClient
                .sql("delete from s_notification.verification where type = :type and value = :value")
                .bind("type", type.getType().toLowerCase(Locale.ROOT))
                .bind("value", value)
                .then();
    }

    @Override
    public Mono<Void> deleteVerificationByCode(VerificationType type, String value, String code) {
        return this.databaseClient
                .sql("delete from s_notification.verification where type = :type and value = :value and code = :code")
                .bind("code", code)
                .bind("type", type.getType().toLowerCase(Locale.ROOT))
                .bind("value", value)
                .then();
    }

    @Override
    public Mono<Void> decrementRemainingAttempts(VerificationType type, String value) {
        // by type and value: a wrong code designates no row
        return this.databaseClient
                .sql("update s_notification.verification set remaining_attempts = remaining_attempts - 1 "
                        + "where type = :type and value = :value and remaining_attempts > 0")
                .bind("type", type.getType().toLowerCase(Locale.ROOT))
                .bind("value", value)
                .then();
    }
}
