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

    /** Le certificat d'enrôlement, ou {@code null} (WARN qui nomme l'enrôlement, jamais la valeur) s'il est illisible. */
    static X509Certificate readCertificate(String enrollmentId, String encoded) {
        if (encoded == null || encoded.isBlank()) {
            log.warn("enrôlement {} : aucun certificat en base, les appareils qui s'en réclament seront refusés", enrollmentId);
            return null;
        }
        try {
            KeyStore sslKeyStore = KeyStore.getInstance(CryptoUtils.PKCS_12, CryptoUtils.PLATFORM_PKCS12_PROVIDER);
            sslKeyStore.load(new ByteArrayInputStream(Base64.decode(encoded)), CryptoUtils.KEYSTORE_PASSWORD);
            return (X509Certificate) sslKeyStore.getCertificate(CryptoUtils.CERTIFICATE_NAME);
        } catch (GeneralSecurityException | IOException | RuntimeException e) {
            log.warn("enrôlement {} : certificat illisible en base ({}), les appareils qui s'en réclament seront refusés",
                    enrollmentId, e.getClass().getSimpleName());
            return null;
        }
    }

    /** La clé publique de la plateforme pour cet enrôlement, ou {@code null} si elle est illisible. */
    static PublicKey readPlatformKey(String enrollmentId, String encoded) {
        if (encoded == null || encoded.isBlank()) {
            log.warn("enrôlement {} : aucune clé de plateforme en base, les appareils qui s'en réclament seront refusés", enrollmentId);
            return null;
        }
        try {
            KeyFactory factory = KeyFactory.getInstance(CryptoUtils.ALGORITHM);
            return factory.generatePublic(new X509EncodedKeySpec(Base64.decode(encoded)));
        } catch (GeneralSecurityException | RuntimeException e) {
            log.warn("enrôlement {} : clé de plateforme illisible en base ({}), les appareils qui s'en réclament seront refusés",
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

        // Une ligne illisible ne fait plus tomber toute la lecture des enrôlements du locataire (2026-10-03,
        // même traitement que readPublicKey des devices) : l'enrôlement est lu SANS certificat ni clé, reste
        // listé et supprimable, et DeviceManager.enrollmentViolation refuse tout appareil qui s'en réclame.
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
            sslKeyStore.store(keyStoreOs, null); // sans mot de passe : ni chiffrement (illusoire avec un mot de passe vide) ni itérations (ADR 0027)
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
                // Dette 29 : zéro ligne supprimée = rien n'a eu lieu → 404, pas 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.ENROLLMENT_NOT_FOUND.getError(enrollment.getId())));
    }

    @Override
    public Mono<Boolean> consumeEnrollment(Tenant tenant, String enrollmentId) {
        // DELETE … RETURNING : la ligne n'est rendue qu'à la requête qui l'a effectivement supprimée.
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
