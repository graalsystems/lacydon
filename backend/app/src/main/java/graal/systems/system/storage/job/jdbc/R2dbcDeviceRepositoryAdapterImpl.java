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
import graal.systems.system.Device;
import graal.systems.system.adapter.DeviceRepositoryAdapter;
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

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcDeviceRepositoryAdapterImpl implements DeviceRepositoryAdapter {

    private final DatabaseClient databaseClient;
    /** The tenants' vault: seals the kubeconfig of {@code target} (debt 39). Absent if its module is turned off. */
    private final org.springframework.beans.factory.ObjectProvider<graal.systems.core.adapter.TenantSecretStore> tenantSecretStoreProvider;

    private graal.systems.core.adapter.TenantSecretStore tenantSecretStore() {
        return this.tenantSecretStoreProvider.getIfAvailable();
    }
    @Getter
    private final ObjectMapper objectMapper;

    /**
     * A device's public key, or {@code null} if the row carries an unreadable one (2026-10-03). Before,
     * the mapper threw: ONE unreadable row turned every read of the tenant's devices into a 500,
     * and so every job deletion (which goes through them) — a denial of service through one row.
     * Without a key, the device remains listed and deletable, but signs nothing any more: {@code
     * DeviceRequestVerifier} refuses a device without a key. The log names the device, never the value.
     */
    static PublicKey readPublicKey(String deviceId, String encoded) {
        if (encoded == null || encoded.isBlank()) {
            log.warn("device {}: no public key in the database, its signed requests will be refused", deviceId);
            return null;
        }
        try {
            KeyFactory factory = KeyFactory.getInstance(CryptoUtils.ALGORITHM);
            return factory.generatePublic(new X509EncodedKeySpec(Base64.decode(encoded)));
        } catch (GeneralSecurityException | RuntimeException e) {
            log.warn("device {}: unreadable public key in the database ({}), its signed requests will be refused",
                    deviceId, e.getClass().getSimpleName());
            return null;
        }
    }

    public BiFunction<Row, RowMetadata, Device> deviceMapper = (row, meta) -> {
        Device device = new Device();
        device.setId(row.get("id", String.class));

        device.setPublicKey(readPublicKey(device.getId(), row.get("public_key", String.class)));

        device.setName(row.get("name", String.class));
        device.setType(row.get("type", String.class));
        device.setUpdated(row.get("updated", Instant.class));
        device.setCreated(row.get("created", Instant.class));
        device.setDescription(row.get("description", String.class));
        device.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        device.setLabels(JsonUtils.parseJson(getObjectMapper(), row.get("labels", String.class), new TypeReference<>() {
        }));
        device.setProperties(JsonUtils.parseJson(getObjectMapper(), row.get("properties", String.class), new TypeReference<>() {
        }));
        device.setCountry(row.get("country", String.class));
        device.setLocation(row.get("location", String.class));
        device.setTarget(JsonUtils.parseJson(getObjectMapper(), KubeconfigSealing.open(tenantSecretStore(), getObjectMapper(), row.get("tenant_id", String.class), "device", row.get("id", String.class), row.get("target", String.class)), new TypeReference<>() {
        }));
        device.setAllowedInstanceTypes(JsonUtils.parseJson(getObjectMapper(), row.get("allowed_instance_types", String.class), new TypeReference<>() {
        }));
        device.setTrusted(Boolean.TRUE.equals(row.get("trusted", Boolean.class)));
        // ADR 0085: written by the consumer of edge events (presence), never by updateDevice.
        device.setOnline(row.get("online", Boolean.class));
        device.setLastSeen(row.get("last_seen", Instant.class));
        device.setAgentVersion(row.get("agent_version", String.class));
        return device;
    };

    @Override
    public Mono<Device> updateDevice(Tenant tenant, Device device) {
        return this.databaseClient
                .sql("""
                        update s_system.device set 
                        name = :name, 
                        description = :description, 
                        metadata = :metadata,
                        target = :target,
                        allowed_instance_types = :allowed_instance_types,
                        labels = :labels,
                        properties = :properties,
                        trusted = :trusted,
                        updated = :updated
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("name", device.getName())
                .bind("description", fromOrEmpty(device.getDescription(), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, device.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("updated", device.getUpdated())
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, device.getLabels(), new TypeReference<>() {
                }), String.class))
                .bind("properties", fromOrEmpty(JsonUtils.toJson(this.objectMapper, device.getProperties(), new TypeReference<>() {
                }), String.class))
                .bind("allowed_instance_types", fromOrEmpty(JsonUtils.toJson(this.objectMapper, device.getAllowedInstanceTypes(), new TypeReference<>() {
                }), String.class))
                .bind("target", fromOrEmpty(KubeconfigSealing.seal(tenantSecretStore(), this.objectMapper, tenant != null ? tenant.getId() : null, "device", device.getId(), JsonUtils.toJson(this.objectMapper, device.getTarget(), new TypeReference<>() {
                })), String.class))
                .bind("trusted", device.isTrusted())
                .bind("tenant_id", tenant.getId())
                .bind("id", device.getId())
                .fetch().rowsUpdated()
                // Debt 29: zero rows written = the resource is no longer there (or out of scope) → 404, not 200.
                .flatMap(NothingWrittenException.atLeastOne(device, () -> StandardErrorCodes.DEVICE_NOT_FOUND.getError(device.getId())))
                ;
    }

    @Override
    public Mono<Device> createDevice(Tenant tenant, Device device) {
        String b64PublicKey = Base64.toBase64String(device.getPublicKey().getEncoded());

        return this.databaseClient
                .sql("""
                        insert into s_system.device (
                            id,
                            tenant_id,
                            type,
                            name,
                            description,
                            location,
                            country,
                            labels,
                            properties,
                            target,
                            created, 
                            updated,
                            metadata,
                            public_key,
                            allowed_instance_types,
                            trusted,
                            online,
                            agent_version
                        ) values (
                            :id,
                            :tenant_id,
                            :type,
                            :name, 
                            :description,
                            :location,
                            :country,
                            :labels,
                            :properties,
                            :target,
                            :created, 
                            :updated,
                            :metadata,
                            :public_key,
                            :allowed_instance_types,
                            :trusted,
                            :online,
                            :agent_version
                        )
                        """)
                .bind("id", device.getId())
                .bind("tenant_id", tenant.getId())
                .bind("type", fromOrEmpty(device.getType(), String.class))
                .bind("name", device.getName())
                .bind("description", fromOrEmpty(device.getDescription(), String.class))
                .bind("country", fromOrEmpty(device.getCountry(), String.class))
                .bind("location", fromOrEmpty(device.getLocation(), String.class))
                .bind("public_key", b64PublicKey)
                // A device is born UNTRUSTED, whatever the object carries (ADR 0027).
                .bind("trusted", false)
                // ADR 0085: an agent device is born offline, with the agent version of its enrollment.
                .bind("online", fromOrEmpty(device.getOnline(), Boolean.class))
                .bind("agent_version", fromOrEmpty(device.getAgentVersion(), String.class))
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, device.getLabels(), new TypeReference<>() {
                }), String.class))
                .bind("properties", fromOrEmpty(JsonUtils.toJson(this.objectMapper, device.getProperties(), new TypeReference<>() {
                }), String.class))
                .bind("target", fromOrEmpty(KubeconfigSealing.seal(tenantSecretStore(), this.objectMapper, tenant != null ? tenant.getId() : null, "device", device.getId(), JsonUtils.toJson(this.objectMapper, device.getTarget(), new TypeReference<>() {
                })), String.class))
                .bind("created", device.getCreated())
                .bind("updated", device.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, device.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("allowed_instance_types", fromOrEmpty(JsonUtils.toJson(this.objectMapper, device.getAllowedInstanceTypes(), new TypeReference<>() {
                }), String.class))
                .then()
                .thenReturn(device);
    }

    @Override
    public Mono<Void> deleteDevice(Tenant tenant, Device device) {
        return this.databaseClient
                .sql("delete from s_system.device where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", device.getId())
                .fetch().rowsUpdated()
                // Debt 29: zero rows deleted = nothing happened → 404, not 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.DEVICE_NOT_FOUND.getError(device.getId())));
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Device> findAllDevices(Tenant tenant) {
        String sql = "select * from s_system.device where tenant_id = :tenant_id";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .map(this.deviceMapper)
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Page<Device>> findAllDevices(Tenant tenant, Pageable pageable) {
        return findAllDevices(tenant, pageable, null);
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Page<Device>> findAllDevices(Tenant tenant, Pageable pageable, Boolean online) {
        // online: a bound boolean, never concatenated; absent, the previous query.
        String sql = "select * from s_system.device where tenant_id = :tenant_id"
                + (online == null ? "" : " and online = :online")
                + " limit :limit offset :offset";
        DatabaseClient.GenericExecuteSpec spec = this.databaseClient.sql(sql);
        if (online != null) {
            spec = spec.bind("online", online);
        }
        return spec
                .bind("tenant_id", tenant.getId())
                .bind("limit", pageable.getPageSize())
                .bind("offset", pageable.getOffset())
                .map(this.deviceMapper)
                .all()
                .collectList()
                .map(r -> new PageImpl<>(r, pageable, 0)); // TODO
    }

    @Transactional(readOnly = true)
    public Mono<Device> findDeviceById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_system.device where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.deviceMapper)
                .one();
    }
}
