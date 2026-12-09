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

/** Forme de {@code DataConnection} au contrat ({@code merged.yaml}) : snake_case, champs vides omis. */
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
    @JsonProperty("auth_type")
    private String authType;
    @JsonProperty("auth_header")
    private String authHeader;
    /** ADR 0112 : les modes OAuth d'une API REST. */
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
    /** Lot KG1 : l'identité vient du KDC géré du locataire (vrai ou absent). */
    @JsonProperty("kerberos_managed")
    private Boolean kerberosManaged;
    /** ADR 0114, lot K2 : l'identité Kerberos du projet désignée (NON_EMPTY : absente d'une connexion qui n'en désigne pas). */
    @JsonProperty("kerberos_identity_id")
    private String kerberosIdentityId;
    /** ADR 0114, K2 (PR 3) : la projection de l'identité pour un run, en mémoire seulement — jamais rendue ni lue. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private graal.systems.system.KerberosProjection kerberosProjection;
    @JsonProperty("datanodes")
    private java.util.List<String> datanodes;
    @JsonProperty("catalog_sync")
    private Boolean catalogSync;
    @JsonProperty("hive_version")
    private String hiveVersion;

    /** ADR 0108 : l'entrepôt géré désigné, le flux géré désigné ; {@code managed} est posé par le serveur. */
    @JsonProperty("data_warehouse_id")
    private String dataWarehouseId;

    @JsonProperty("stream_id")
    private String streamId;

    /** ADR 0120 : le magasin géré désigné, posé par le serveur (jamais lu d'un corps : {@code DataConnections#validate}). */
    @JsonProperty("data_store_id")
    private String dataStoreId;

    @JsonProperty("managed")
    private Boolean managed;
}
