package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;

/**
 * Formes des magasins gérés au contrat (ADR 0120, {@code merged.yaml}) : snake_case, champs vides omis, et ce que le
 * serveur pose en LECTURE SEULE (un corps qui les écrit est ignoré). Les identifiants des secrets du coffre et l'état
 * voulu ({@code stopped}) ne sortent jamais.
 */
public final class DataStoreMixins {

    private DataStoreMixins() {
    }

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public abstract static class DataStoreMixin {
        @JsonProperty("project_id")
        private String projectId;
        @JsonProperty("infrastructure_id")
        private String infrastructureId;
        @JsonProperty("instance_type")
        private String instanceType;
        @JsonProperty("storage_size")
        private String storageSize;
        @JsonProperty("storage_class")
        private String storageClass;
        @JsonProperty(value = "family", access = JsonProperty.Access.READ_ONLY)
        private String family;
        @JsonProperty(value = "version", access = JsonProperty.Access.READ_ONLY)
        private String version;
        @JsonProperty(value = "status", access = JsonProperty.Access.READ_ONLY)
        private String status;
        @JsonProperty(value = "endpoints", access = JsonProperty.Access.READ_ONLY)
        private java.util.List<graal.systems.system.DataStoreEndpoint> endpoints;
        @JsonProperty(value = "tls_certificate", access = JsonProperty.Access.READ_ONLY)
        private String tlsCertificate;
        @JsonProperty(value = "connection_id", access = JsonProperty.Access.READ_ONLY)
        private String connectionId;
        @JsonIgnore
        private boolean stopped;
        @JsonIgnore
        private String readSecretId;
        @JsonIgnore
        private String writeSecretId;
        /** Revue du 2026-11-14 : il sortait dans le JSON ({@code adminSecretId}), seul des trois. */
        @JsonIgnore
        private String adminSecretId;

        @JsonIgnore
        abstract boolean isStopped();

        @JsonIgnore
        abstract String getReadSecretId();

        @JsonIgnore
        abstract String getWriteSecretId();

        @JsonIgnore
        abstract String getAdminSecretId();
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public abstract static class ReplicationMixin {
    }

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public abstract static class EndpointMixin {
    }

    /** Le discriminant est {@code engine}, comme le {@code type} des options d'un entrepôt. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "engine")
    public abstract static class OptionsMixin {
    }

    @JsonTypeName("qdrant")
    public abstract static class QdrantOptionsMixin {
        /** Posé par le serveur à {@code replication.copies} : la valeur à passer à chaque création de collection. */
        @JsonProperty(value = "replication_factor", access = JsonProperty.Access.READ_ONLY)
        private Integer replicationFactor;
    }

    /** Ecphoria : les options sont posées à la création ; les clés clientes ne portent que leur empreinte. */
    @JsonTypeName("ecphoria")
    public abstract static class EcphoriaOptionsMixin {
        @JsonProperty("lexical_profile")
        private String lexicalProfile;
        @JsonProperty("client_keys")
        private java.util.List<graal.systems.system.EcphoriaDataStoreOptions.ClientKey> clientKeys;
        @JsonProperty("external_clients")
        private java.util.List<graal.systems.system.EcphoriaDataStoreOptions.ExternalClient> externalClients;
    }

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public abstract static class EcphoriaEmbeddingMixin {
    }

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public abstract static class EcphoriaClientKeyMixin {
    }

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public abstract static class EcphoriaExternalClientMixin {
        @JsonProperty("pod_labels")
        private java.util.Map<String, String> podLabels;
    }

    @JsonTypeName("opensearch")
    public abstract static class OpenSearchOptionsMixin {
    }

    @JsonTypeName("neo4j")
    public abstract static class Neo4jOptionsMixin {
    }

    @JsonTypeName("milvus")
    public abstract static class MilvusOptionsMixin {
    }

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public abstract static class EnginePolicyMixin {
        @JsonProperty(value = "engine", access = JsonProperty.Access.READ_ONLY)
        private String engine;
        @JsonProperty(value = "tenant_id", access = JsonProperty.Access.READ_ONLY)
        private String tenantId;
        @JsonProperty("min_replicas")
        private Integer minReplicas;
        @JsonProperty("max_replicas")
        private Integer maxReplicas;
        @JsonProperty("default_replicas")
        private Integer defaultReplicas;
        @JsonProperty("max_copies")
        private Integer maxCopies;
        @JsonProperty("licence_reference")
        private String licenceReference;
        @JsonProperty(value = "licence_attested_by", access = JsonProperty.Access.READ_ONLY)
        private String licenceAttestedBy;
        @JsonProperty(value = "licence_attested_at", access = JsonProperty.Access.READ_ONLY)
        private java.time.Instant licenceAttestedAt;
        @JsonProperty(value = "updated", access = JsonProperty.Access.READ_ONLY)
        private java.time.Instant updated;
        @JsonProperty(value = "family", access = JsonProperty.Access.READ_ONLY)
        private String family;
        @JsonProperty(value = "scope", access = JsonProperty.Access.READ_ONLY)
        private String scope;
        @JsonProperty(value = "capability", access = JsonProperty.Access.READ_ONLY)
        private graal.systems.system.DataStoreEnginePolicy.Capability capability;
        @JsonProperty(value = "available", access = JsonProperty.Access.READ_ONLY)
        private Boolean available;
        @JsonProperty(value = "unavailable_reason", access = JsonProperty.Access.READ_ONLY)
        private String unavailableReason;
    }

    public abstract static class CapabilityMixin {
        @JsonProperty("max_replicas")
        private int maxReplicas;
        @JsonProperty("forbidden_replicas")
        private java.util.List<Integer> forbiddenReplicas;
        @JsonProperty("max_copies")
        private int maxCopies;
        @JsonProperty("scale_down")
        private boolean scaleDown;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public abstract static class InspectionMixin {
        @JsonProperty("elapsed_ms")
        private long elapsedMs;
    }
}
