package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.NothingWrittenException;
import graal.systems.core.Tenant;
import graal.systems.system.DataConnection;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.ManagedResource;
import graal.systems.system.adapter.DataConnectionRepositoryAdapter;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/**
 * {@code s_system.data_connection} (changelog {@code db.changelog-job-updates-l07-donnees.xml}). One
 * row per connection, attached to its tenant AND its project: every read filters on both.
 */
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcDataConnectionRepositoryAdapterImpl implements DataConnectionRepositoryAdapter {

    private final DatabaseClient databaseClient;

    static DataConnection map(Row row, RowMetadata meta) {
        DataConnection c = new DataConnection();
        c.setId(row.get("id", String.class));
        c.setProjectId(row.get("project_id", String.class));
        c.setName(row.get("name", String.class));
        c.setDescription(row.get("description", String.class));
        c.setType(row.get("type", String.class));
        c.setKind(row.get("kind", String.class));
        c.setHost(row.get("host", String.class));
        c.setPort(row.get("port", Integer.class));
        c.setDatabase(row.get("database_name", String.class));
        c.setSchema(row.get("schema_name", String.class));
        c.setUsername(row.get("username", String.class));
        c.setSecretId(row.get("secret_id", String.class));
        c.setBucketId(row.get("bucket_id", String.class));
        c.setBaseUrl(row.get("base_url", String.class));
        c.setPath(row.get("path", String.class));
        c.setHostKey(row.get("host_key", String.class));
        c.setSslMode(row.get("ssl_mode", String.class));
        c.setAuthType(row.get("auth_type", String.class));
        c.setAuthHeader(row.get("auth_header", String.class));
        c.setTokenUrl(row.get("token_url", String.class));
        c.setClientId(row.get("client_id", String.class));
        c.setScope(row.get("scope", String.class));
        c.setTokenSubject(row.get("token_subject", String.class));
        c.setRpcPort(row.get("rpc_port", Integer.class));
        c.setAddress(row.get("address", String.class));
        c.setKerberosPrincipal(row.get("kerberos_principal", String.class));
        c.setKerberosKdcs(split(row.get("kerberos_kdcs", String.class)));
        c.setKerberosServicePrincipal(row.get("kerberos_service_principal", String.class));
        c.setDatanodes(split(row.get("datanodes", String.class)));
        c.setCatalogSync(Boolean.TRUE.equals(row.get("catalog_sync", Boolean.class)) ? Boolean.TRUE : null);
        c.setHiveVersion(row.get("hive_version", String.class));
        c.setKerberosManaged(Boolean.TRUE.equals(row.get("kerberos_managed", Boolean.class)) ? Boolean.TRUE : null);
        c.setKerberosIdentityId(row.get("kerberos_identity_id", String.class));
        c.setDataWarehouseId(row.get("data_warehouse_id", String.class));
        c.setStreamId(row.get("stream_id", String.class));
        c.setDataStoreId(row.get("data_store_id", String.class));
        // NON_EMPTY: `false` would be written in every response; an ordinary connection carries none (ADR 0108).
        c.setManaged(Boolean.TRUE.equals(row.get("managed", Boolean.class)) ? Boolean.TRUE : null);
        c.setOwner(row.get("owner", String.class));
        c.setCreated(instant(row.get("created", OffsetDateTime.class)));
        c.setUpdated(instant(row.get("updated", OffsetDateTime.class)));
        return c;
    }

    /** The lists (KDCs, datanodes) are stored joined by commas: their validated items contain none. */
    private static java.util.List<String> split(String value) {
        return value == null || value.isBlank() ? null : java.util.List.of(value.split(","));
    }

    private static String join(java.util.List<String> values) {
        return values == null || values.isEmpty() ? null : String.join(",", values);
    }

    private static Instant instant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    private static OffsetDateTime utc(Instant value) {
        return value == null ? null : value.atOffset(ZoneOffset.UTC);
    }

    @Override
    public Flux<DataConnection> findConnections(Tenant tenant, String projectId) {
        return this.databaseClient.sql("select * from s_system.data_connection where tenant_id = :tenant_id and project_id = :project_id order by name, id")
                .bind("tenant_id", tenant.getId())
                .bind("project_id", projectId)
                .map(R2dbcDataConnectionRepositoryAdapterImpl::map)
                .all();
    }

    @Override
    public Flux<DataConnection> findPublishedConnections(Tenant tenant) {
        return this.databaseClient.sql("select * from s_system.data_connection where tenant_id = :tenant_id and catalog_sync order by id")
                .bind("tenant_id", tenant.getId())
                .map(R2dbcDataConnectionRepositoryAdapterImpl::map)
                .all();
    }

    @Override
    public Flux<DataConnection> findTenantConnections(Tenant tenant) {
        return this.databaseClient.sql("select * from s_system.data_connection where tenant_id = :tenant_id order by project_id, name, id")
                .bind("tenant_id", tenant.getId())
                .map(R2dbcDataConnectionRepositoryAdapterImpl::map)
                .all();
    }

    @Override
    public Mono<DataConnection> findConnectionById(Tenant tenant, String projectId, String id) {
        return this.databaseClient.sql("select * from s_system.data_connection where tenant_id = :tenant_id and project_id = :project_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("project_id", projectId)
                .bind("id", id)
                .map(R2dbcDataConnectionRepositoryAdapterImpl::map)
                .one();
    }

    @Override
    public Flux<DataConnection> findConnectionsByResource(Tenant tenant, ManagedResource kind, String resourceId) {
        // The column comes from a closed enumeration, never from a received text.
        String column = switch (kind) {
            case DATAWAREHOUSE -> "data_warehouse_id";
            case STREAM -> "stream_id";
            case BUCKET -> "bucket_id";
            case DATASTORE -> "data_store_id";
        };
        return this.databaseClient.sql("select * from s_system.data_connection where tenant_id = :tenant_id and " + column
                        + " = :resource_id order by managed desc, created, id")
                .bind("tenant_id", tenant.getId())
                .bind("resource_id", resourceId)
                .map(R2dbcDataConnectionRepositoryAdapterImpl::map)
                .all();
    }

    @Override
    public Mono<DataConnection> createConnection(Tenant tenant, DataConnection c) {
        return bindAll(this.databaseClient.sql("""
                        insert into s_system.data_connection(id, tenant_id, project_id, name, description, type, host, port,
                            database_name, schema_name, username, secret_id, bucket_id, base_url, path, host_key, ssl_mode,
                            auth_type, auth_header, rpc_port, address, kerberos_principal, kerberos_kdcs, kerberos_service_principal,
                            datanodes, catalog_sync, data_warehouse_id, stream_id, data_store_id, managed, owner, created, updated,
                            token_url, client_id, scope, token_subject, hive_version, kerberos_managed, kerberos_identity_id, kind)
                        values (:id, :tenant_id, :project_id, :name, :description, :type, :host, :port,
                            :database_name, :schema_name, :username, :secret_id, :bucket_id, :base_url, :path, :host_key, :ssl_mode,
                            :auth_type, :auth_header, :rpc_port, :address, :kerberos_principal, :kerberos_kdcs, :kerberos_service_principal,
                            :datanodes, :catalog_sync, :data_warehouse_id, :stream_id, :data_store_id, :managed, :owner, :created, :updated,
                            :token_url, :client_id, :scope, :token_subject, :hive_version, :kerberos_managed, :kerberos_identity_id, :kind)
                        """), tenant, c)
                .bind("managed", c.platformManaged())
                .bind("owner", fromOrEmpty(c.getOwner(), String.class))
                .bind("created", utc(c.getCreated()))
                .then()
                .thenReturn(c);
    }

    @Override
    public Mono<DataConnection> updateConnection(Tenant tenant, DataConnection c) {
        return bindAll(this.databaseClient.sql("""
                        update s_system.data_connection set name = :name, description = :description, type = :type, host = :host,
                            port = :port, database_name = :database_name, schema_name = :schema_name, username = :username,
                            secret_id = :secret_id, bucket_id = :bucket_id, base_url = :base_url, path = :path,
                            host_key = :host_key, ssl_mode = :ssl_mode, auth_type = :auth_type, auth_header = :auth_header,
                            rpc_port = :rpc_port, address = :address, kerberos_principal = :kerberos_principal,
                            kerberos_kdcs = :kerberos_kdcs, kerberos_service_principal = :kerberos_service_principal,
                            datanodes = :datanodes, catalog_sync = :catalog_sync, data_warehouse_id = :data_warehouse_id,
                            stream_id = :stream_id, data_store_id = :data_store_id, updated = :updated, token_url = :token_url, client_id = :client_id,
                            scope = :scope, token_subject = :token_subject, hive_version = :hive_version,
                            kerberos_managed = :kerberos_managed, kerberos_identity_id = :kerberos_identity_id, kind = :kind
                        where tenant_id = :tenant_id and project_id = :project_id and id = :id
                        """), tenant, c)
                .fetch().rowsUpdated()
                .flatMap(NothingWrittenException.atLeastOne(c, () -> StandardErrorCodes.CONNECTION_NOT_FOUND.getError(c.getId())));
    }

    @Override
    public Mono<Void> deleteConnection(Tenant tenant, DataConnection c) {
        return this.databaseClient.sql("delete from s_system.data_connection where tenant_id = :tenant_id and project_id = :project_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("project_id", c.getProjectId())
                .bind("id", c.getId())
                .fetch().rowsUpdated()
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.CONNECTION_NOT_FOUND.getError(c.getId())));
    }

    private static DatabaseClient.GenericExecuteSpec bindAll(DatabaseClient.GenericExecuteSpec spec, Tenant tenant, DataConnection c) {
        return spec
                .bind("id", c.getId())
                .bind("tenant_id", tenant.getId())
                .bind("project_id", c.getProjectId())
                .bind("name", c.getName())
                .bind("description", fromOrEmpty(c.getDescription(), String.class))
                .bind("type", c.getType())
                .bind("kind", fromOrEmpty(c.getKind(), String.class))
                .bind("host", fromOrEmpty(c.getHost(), String.class))
                .bind("port", fromOrEmpty(c.getPort(), Integer.class))
                .bind("database_name", fromOrEmpty(c.getDatabase(), String.class))
                .bind("schema_name", fromOrEmpty(c.getSchema(), String.class))
                .bind("username", fromOrEmpty(c.getUsername(), String.class))
                .bind("secret_id", fromOrEmpty(c.getSecretId(), String.class))
                .bind("bucket_id", fromOrEmpty(c.getBucketId(), String.class))
                .bind("base_url", fromOrEmpty(c.getBaseUrl(), String.class))
                .bind("path", fromOrEmpty(c.getPath(), String.class))
                .bind("host_key", fromOrEmpty(c.getHostKey(), String.class))
                .bind("ssl_mode", fromOrEmpty(c.getSslMode(), String.class))
                .bind("auth_type", fromOrEmpty(c.getAuthType(), String.class))
                .bind("auth_header", fromOrEmpty(c.getAuthHeader(), String.class))
                .bind("token_url", fromOrEmpty(c.getTokenUrl(), String.class))
                .bind("client_id", fromOrEmpty(c.getClientId(), String.class))
                .bind("scope", fromOrEmpty(c.getScope(), String.class))
                .bind("token_subject", fromOrEmpty(c.getTokenSubject(), String.class))
                .bind("rpc_port", fromOrEmpty(c.getRpcPort(), Integer.class))
                .bind("address", fromOrEmpty(c.getAddress(), String.class))
                .bind("kerberos_principal", fromOrEmpty(c.getKerberosPrincipal(), String.class))
                .bind("kerberos_kdcs", fromOrEmpty(join(c.getKerberosKdcs()), String.class))
                .bind("kerberos_service_principal", fromOrEmpty(c.getKerberosServicePrincipal(), String.class))
                .bind("datanodes", fromOrEmpty(join(c.getDatanodes()), String.class))
                .bind("catalog_sync", Boolean.TRUE.equals(c.getCatalogSync()))
                .bind("hive_version", fromOrEmpty(c.getHiveVersion(), String.class))
                .bind("kerberos_managed", Boolean.TRUE.equals(c.getKerberosManaged()))
                .bind("kerberos_identity_id", fromOrEmpty(c.getKerberosIdentityId(), String.class))
                .bind("data_warehouse_id", fromOrEmpty(c.getDataWarehouseId(), String.class))
                .bind("stream_id", fromOrEmpty(c.getStreamId(), String.class))
                .bind("data_store_id", fromOrEmpty(c.getDataStoreId(), String.class))
                .bind("updated", utc(c.getUpdated()));
    }
}
