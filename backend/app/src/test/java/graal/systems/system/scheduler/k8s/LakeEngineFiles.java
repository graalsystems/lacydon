package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import graal.systems.system.adapter.DedicatedEngineCatalogAdapter;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** The files of a dedicated Trino that asks before reading, as the platform writes them, for a real engine. */
public final class LakeEngineFiles {

    /**
     * By path under {@code /etc}.
     *
     * @param host   the name in the certificate of the engine
     * @param schema the schema of the organization in the lake
     */
    public static Map<String, byte[]> of(String decisionsUrl, String key, String readOnlyPassword, String writerPassword,
                                         String readerPassword, String host, String schema) {
        return of(decisionsUrl, key, readOnlyPassword, writerPassword, readerPassword, host, schema, false);
    }

    /** {@code metadata}: the sessions of the lake also read the lists of a SQL driver (ADR 0139). */
    public static Map<String, byte[]> of(String decisionsUrl, String key, String readOnlyPassword, String writerPassword,
                                         String readerPassword, String host, String schema, boolean metadata) {
        Map<String, Object> root = DedicatedSqlEngineTemplateComplianceTest.model("trino", "coordinator");
        root.put("workers", 0);
        Map<String, Object> iceberg = new LinkedHashMap<>();
        iceberg.put("catalog", "iceberg");
        iceberg.put("uri", "http://unused");
        iceberg.put("warehouse", "graal");
        iceberg.put("oauthUri", "http://unused");
        iceberg.put("scope", "polaris");
        iceberg.put("schema", schema);
        iceberg.put("s3Endpoint", "http://unused");
        iceberg.put("s3Region", "us-east-1");
        iceberg.put("pathStyle", true);
        iceberg.put("writer", DedicatedEngineCatalogAdapter.WRITER_USER);
        iceberg.put("reader", DedicatedEngineCatalogAdapter.READER_USER);
        iceberg.put("apiPort", 8080);
        Map<String, String> secret = DedicatedSqlEngineTemplateComplianceTest.adapter().secretData("trino", readOnlyPassword,
                SelfSignedCertificate.generate(List.of(host), Instant.now()));
        KubernetesManagedSqlEngineSchedulerAdapter.withIcebergCatalog(root, secret, new DedicatedEngineCatalogAdapter.Resolved(
                iceberg, "unused:unused", writerPassword, readerPassword, Set.of(),
                new DedicatedEngineCatalogAdapter.Decisions(decisionsUrl, key, metadata)));
        String configMap = new FreemarkerRenderer(Optional.empty()).renderFromTemplateAsString("dwh.configmap.yaml.ftl", root);

        Map<String, byte[]> files = new LinkedHashMap<>();
        @SuppressWarnings("unchecked")
        Map<String, String> data = (Map<String, String>) DedicatedSqlEngineTemplateComplianceTest.load(configMap).get("data");
        data.forEach((name, content) -> {
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            if ("config-coordinator.properties".equals(name)) {
                files.put("trino/config.properties", bytes);
            } else if (content.startsWith("connector.name")) {
                files.put("trino/catalog/" + name, bytes);
            } else if (!"config-worker.properties".equals(name)) {
                files.put("trino/" + name, bytes);
            }
        });
        secret.forEach((name, content) -> files.put("graal-auth/" + name, Base64.getDecoder().decode(content)));
        return files;
    }

    private LakeEngineFiles() {
    }
}
