package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Shape of {@code DataConnection} in the contract ({@code merged.yaml}): snake_case, empty fields omitted. */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public abstract class DataConnectionMixin {
    @JsonProperty("project_id")
    private String projectId;
    @JsonProperty("secret_id")
    private String secretId;
    @JsonProperty("bucket_id")
    private String bucketId;
    @JsonProperty("base_url")
    private String baseUrl;
    @JsonProperty("host_key")
    private String hostKey;
    @JsonProperty("ssl_mode")
    private String sslMode;
    @JsonProperty("kind")
    private String kind;
    @JsonProperty("auth_type")
    private String authType;
    @JsonProperty("auth_header")
    private String authHeader;
    /** ADR 0112: the OAuth modes of a REST API. */
    @JsonProperty("token_url")
    private String tokenUrl;
    @JsonProperty("client_id")
    private String clientId;
    @JsonProperty("scope")
    private String scope;
    @JsonProperty("token_subject")
    private String tokenSubject;
    @JsonProperty("rpc_port")
    private Integer rpcPort;
    @JsonProperty("address")
    private String address;
    @JsonProperty("kerberos_principal")
    private String kerberosPrincipal;
    @JsonProperty("kerberos_kdcs")
    private java.util.List<String> kerberosKdcs;
    @JsonProperty("kerberos_service_principal")
    private String kerberosServicePrincipal;
    /** Lot KG1: the identity comes from the tenant's managed KDC (true or absent). */
    @JsonProperty("kerberos_managed")
    private Boolean kerberosManaged;
    /**
     * ADR 0114, lot K2: the designated Kerberos identity of the project (NON_EMPTY: absent from a connection that
     * designates none).
     */
    @JsonProperty("kerberos_identity_id")
    private String kerberosIdentityId;
    /** ADR 0114, K2 (PR 3): the projection of the identity for a run, in memory only — never returned or read. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private graal.systems.system.KerberosProjection kerberosProjection;
    @JsonProperty("datanodes")
    private java.util.List<String> datanodes;
    @JsonProperty("catalog_sync")
    private Boolean catalogSync;
    @JsonProperty("hive_version")
    private String hiveVersion;

    /** ADR 0108: the designated managed warehouse, the designated managed stream; {@code managed} is set by the server. */
    @JsonProperty("data_warehouse_id")
    private String dataWarehouseId;

    @JsonProperty("stream_id")
    private String streamId;

    /** ADR 0120: the designated managed data store, set by the server (never read from a body: {@code DataConnections#validate}). */
    @JsonProperty("data_store_id")
    private String dataStoreId;

    @JsonProperty("managed")
    private Boolean managed;
}
