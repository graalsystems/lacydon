package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * Les images des magasins gérés que les TESTS emploient (ADR 0120) : celles des valeurs du chart de dev et de prod
 * ({@code api.datastoreImages}), épinglées par digest. Le code principal n'en porte aucune (DP-1, 2026-11-12,
 * {@code OperatorNeutralityTest}) ; {@link DataStoreImagePinningTest} vérifie qu'elles sont celles du chart.
 */
final class DataStoreTestImages {

    static final String QDRANT = "registry.example.com/dockerhub-proxy/qdrant/qdrant:v1.15.5-unprivileged"
            + "@sha256:48c12634a17d8d54f4e3fb95c2b081668039e6e4517ebba57be1882109199ae7";
    static final String OPENSEARCH = "registry.example.com/dockerhub-proxy/opensearchproject/opensearch:2.19.3"
            + "@sha256:e96cc6ae1500a073d973c0906f30f7cf4d9c461f32f855f9242a2da933660cdd";
    static final String NEO4J = "registry.example.com/dockerhub-proxy/library/neo4j:5.26-community"
            + "@sha256:577eb43120e8688e62e753e962c47d30044ecaa95147ee5386c29f226b878008";
    static final String NEO4J_ENTERPRISE = "registry.example.com/dockerhub-proxy/library/neo4j:5.26-enterprise"
            + "@sha256:1ae938cc9ae90bc070acea6ccd9b6d4fc3775b2c9c32f9414e88e820ce7cd2ac";
    static final String MILVUS = "registry.example.com/dockerhub-proxy/milvusdb/milvus:v2.5.18"
            + "@sha256:36c2908090907163c7430a79b87dde9ce130d0c64c3fd0fc94d92dcc15d58c7f";
    static final String ECPHORIA = "registry.example.com/ghcr-proxy/graalsystems/ecphoria:0.3.1-memory"
            + "@sha256:596f611549e770d3ba7c694a83f371a8636c0be820fe54f51f36ecb246b11266";

    private DataStoreTestImages() {
    }
}
