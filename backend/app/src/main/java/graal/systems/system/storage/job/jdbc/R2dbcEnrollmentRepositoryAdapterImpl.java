package graal.systems.system.storage.job.jdbc;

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

import graal.systems.core.NothingWrittenException;
import graal.systems.system.StandardErrorCodes;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import graal.systems.system.CryptoUtils;
import graal.systems.system.Enrollment;
import graal.systems.system.adapter.EnrollmentRepositoryAdapter;
import graal.systems.core.Tenant;
import graal.systems.core.json.JsonUtils;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bouncycastle.util.encoders.Base64;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PublicKey;
import java.security.cert.X509Certificate;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcEnrollmentRepositoryAdapterImpl implements EnrollmentRepositoryAdapter {

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    /** The enrollment certificate, or {@code null} (WARN that names the enrollment, never the value) if unreadable. */
    static X509Certificate readCertificate(String enrollmentId, String encoded) {
        if (encoded == null || encoded.isBlank()) {
            log.warn("enrollment {}: no certificate in the database, devices that claim it will be refused", enrollmentId);
            return null;
        }
        try {
            KeyStore sslKeyStore = KeyStore.getInstance(CryptoUtils.PKCS_12, CryptoUtils.PLATFORM_PKCS12_PROVIDER);
            sslKeyStore.load(new ByteArrayInputStream(Base64.decode(encoded)), CryptoUtils.KEYSTORE_PASSWORD);
            return (X509Certificate) sslKeyStore.getCertificate(CryptoUtils.CERTIFICATE_NAME);
        } catch (GeneralSecurityException | IOException | RuntimeException e) {
            log.warn("enrollment {}: unreadable certificate in the database ({}), devices that claim it will be refused",
                    enrollmentId, e.getClass().getSimpleName());
            return null;
        }
    }

    /** The platform's public key for this enrollment, or {@code null} if it is unreadable. */
    static PublicKey readPlatformKey(String enrollmentId, String encoded) {
        if (encoded == null || encoded.isBlank()) {
            log.warn("enrollment {}: no platform key in the database, devices that claim it will be refused", enrollmentId);
            return null;
        }
        try {
            KeyFactory factory = KeyFactory.getInstance(CryptoUtils.ALGORITHM);
            return factory.generatePublic(new X509EncodedKeySpec(Base64.decode(encoded)));
        } catch (GeneralSecurityException | RuntimeException e) {
            log.warn("enrollment {}: unreadable platform key in the database ({}), devices that claim it will be refused",
                    enrollmentId, e.getClass().getSimpleName());
            return null;
        }
    }

    public BiFunction<Row, RowMetadata, Enrollment> enrollmentMapper = (row, meta) -> {
        Enrollment enrollment = new Enrollment();
        enrollment.setId(row.get("id", String.class));
        enrollment.setUpdated(row.get("updated", Instant.class));
        enrollment.setCreated(row.get("created", Instant.class));
        enrollment.setDescription(row.get("description", String.class));

        // An unreadable row no longer brings down the whole read of the tenant's enrollments (2026-10-03,
        // same treatment as readPublicKey of devices): the enrollment is read WITHOUT certificate or key, remains
        // listed and deletable, and DeviceManager.enrollmentViolation refuses any device that claims it.
        enrollment.setDeviceCertificate(readCertificate(enrollment.getId(), row.get("device_certificate", String.class)));
        enrollment.setPlatformPublicKey(readPlatformKey(enrollment.getId(), row.get("platform_public_key", String.class)));

        enrollment.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        return enrollment;
    };

    @Override
    public Mono<Enrollment> createEnrollment(Tenant tenant, Enrollment enrollment) {

        String b64DeviceCertificate;
        try {
            X509Certificate enrollmentCertificate = enrollment.getDeviceCertificate();
            KeyStore sslKeyStore = KeyStore.getInstance(CryptoUtils.PKCS_12, CryptoUtils.PLATFORM_PKCS12_PROVIDER);
            sslKeyStore.load(null, null);
            sslKeyStore.setCertificateEntry(CryptoUtils.CERTIFICATE_NAME, enrollmentCertificate);
            ByteArrayOutputStream keyStoreOs = new ByteArrayOutputStream();
            sslKeyStore.store(keyStoreOs, null); // no password: neither encryption (illusory with an empty password) nor iterations (ADR 0027)
            b64DeviceCertificate = Base64.toBase64String(keyStoreOs.toByteArray());
        } catch (GeneralSecurityException | IOException e) {
            throw new RuntimeException(e);
        }

        String b64PlatformPublicKey = Base64.toBase64String(enrollment.getPlatformPublicKey().getEncoded());

        return this.databaseClient
                .sql("""
                        insert into s_system.enrollment (
                            id, 
                            tenant_id, 
                            created, 
                            description, 
                            updated,
                            device_certificate,
                            platform_public_key,
                            metadata
                        ) values (
                            :id, 
                            :tenant_id, 
                            :created, 
                            :description, 
                            :updated,
                            :device_certificate,
                            :platform_public_key,
                            :metadata
                        )
                        """)
                .bind("id", enrollment.getId())
                .bind("tenant_id", tenant.getId())
                .bind("description", fromOrEmpty(enrollment.getDescription(), String.class))
                .bind("created", enrollment.getCreated())
                .bind("updated", enrollment.getUpdated())
                .bind("device_certificate", b64DeviceCertificate)
                .bind("platform_public_key", b64PlatformPublicKey)
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, enrollment.getMetadata(), new TypeReference<>() {
                }), String.class))
                .then()
                .thenReturn(enrollment);
    }

    @Override
    public Mono<Void> deleteEnrollment(Tenant tenant, Enrollment enrollment) {
        return this.databaseClient
                .sql("delete from s_system.enrollment where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", enrollment.getId())
                .fetch().rowsUpdated()
                // Debt 29: zero rows deleted = nothing happened → 404, not 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.ENROLLMENT_NOT_FOUND.getError(enrollment.getId())));
    }

    @Override
    public Mono<Boolean> consumeEnrollment(Tenant tenant, String enrollmentId) {
        // DELETE … RETURNING: the row is only returned to the query that actually deleted it.
        return this.databaseClient
                .sql("delete from s_system.enrollment where tenant_id = :tenant_id and id = :id returning id")
                .bind("tenant_id", tenant.getId())
                .bind("id", enrollmentId)
                .map((row, meta) -> row.get("id", String.class))
                .all()
                .hasElements();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Enrollment> findAllEnrollments(Tenant tenant) {
        String sql = "select * from s_system.enrollment where tenant_id = :tenant_id";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .map(this.enrollmentMapper)
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Page<Enrollment>> findAllEnrollments(Tenant tenant, Pageable pageable) {
        String sql = "select * from s_system.enrollment where tenant_id = :tenant_id limit :limit offset :offset";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .bind("limit", pageable.getPageSize())
                .bind("offset", pageable.getOffset())
                .map(this.enrollmentMapper)
                .all()
                .collectList()
                .map(r -> new PageImpl<>(r, pageable, 0)); // TODO
    }

    @Transactional(readOnly = true)
    public Mono<Enrollment> findEnrollmentById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_system.enrollment where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.enrollmentMapper)
                .one();
    }
}
