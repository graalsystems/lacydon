package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Images of managed data stores (ADR 0120; security review of 2026-11-14, finding 9; DP-1 of 2026-11-12). The
 * main code has NO default ({@code application.yml}: empty = 501); the operator sets them in their chart's
 * values ({@code api.datastoreImages}), PINNED by digest, the tag remaining readable. The image rule accepts
 * this form, and refuses an image outside the admitted registries
 * ({@code graal.datawarehouse.managed.image-registries}).
 */
class DataStoreImagePinningTest {

    static final Pattern PINNED = Pattern.compile("[a-z0-9.-]+(:[0-9]+)?/[a-z0-9./_-]+:[A-Za-z0-9._-]+@sha256:[0-9a-f]{64}");

    static Map<String, String> chartKeys() {
        Map<String, String> images = new LinkedHashMap<>();
        images.put("qdrant", DataStoreTestImages.QDRANT);
        images.put("opensearch", DataStoreTestImages.OPENSEARCH);
        images.put("neo4j", DataStoreTestImages.NEO4J);
        images.put("neo4jEnterprise", DataStoreTestImages.NEO4J_ENTERPRISE);
        images.put("milvus", DataStoreTestImages.MILVUS);
        images.put("ecphoria", DataStoreTestImages.ECPHORIA);
        return images;
    }

    /**
     * The operator's deployment repository: system property {@code graal.operator.dir}, otherwise variable
     * {@code GRAAL_OPERATOR_DIR}, otherwise {@code ../lacydon-deploy} next to the repository root.
     */
    static Path operatorDir() {
        String dir = System.getProperty("graal.operator.dir", System.getenv("GRAAL_OPERATOR_DIR"));
        Path root = Path.of(System.getProperty("basedir", ".")).resolve("../..").toAbsolutePath().normalize();
        return dir == null || dir.isBlank() ? root.resolve("../lacydon-deploy").normalize() : root.resolve(dir).normalize();
    }

    @Test
    @DisplayName("application.yml has no default image (DP-1): empty = 501 datastore.<engine>")
    void applicationYmlHasNoDefaultImage() throws IOException {
        String yml = Files.readString(Path.of(System.getProperty("basedir", ".")).resolve("src/main/resources/application.yml"));
        for (String variable : List.of("QDRANT", "OPENSEARCH", "NEO4J", "NEO4J_ENTERPRISE", "MILVUS", "ECPHORIA")) {
            Matcher m = Pattern.compile("\\$\\{GRAAL_DATASTORE_" + variable + "_IMAGE:([^}]*)}").matcher(yml);
            assertThat(m.find()).as(variable + " in application.yml").isTrue();
            assertThat(m.group(1)).as(variable).isEmpty();
        }
        assertThat(new QdrantEngine("", true).unavailable()).contains("is empty");
        assertThat(new MilvusEngine(null).unavailable()).contains("is empty");
        assertThat(new EcphoriaEngine("").unavailable()).contains("is empty");
        assertThat(new EcphoriaEngine(null).unavailable()).contains("graal.datastore.ecphoria.image");
    }

    @Test
    @DisplayName("the chart has the key api.datastoreImages.ecphoria, EMPTY, rendered like the others as GRAAL_DATASTORE_ECPHORIA_IMAGE; Ecphoria's TLS is false by default")
    void chartDeclaresEcphoriaEmptyAndTlsOff() throws IOException {
        Path chart = Path.of(System.getProperty("basedir", ".")).resolve("../../deploy/graal").toAbsolutePath().normalize();
        Path valuesFile = chart.resolve("values.yaml");
        assumeTrue(Files.exists(valuesFile), "no chart at " + chart);
        String values = Files.readString(valuesFile);
        String images = values.substring(values.indexOf("\n  datastoreImages:"));
        images = images.substring(0, images.indexOf("\n  # Ecphoria, REST"));
        // Each engine of the chart is empty by default; Ecphoria is one of them, without an image.
        assertThat(images).containsPattern("\\n    ecphoria: \"\"(\\n|$)");
        Matcher declared = Pattern.compile("\n    ([A-Za-z0-9]+): \"([^\"]*)\"").matcher(images);
        int count = 0;
        while (declared.find()) {
            assertThat(declared.group(2)).as("api.datastoreImages." + declared.group(1)).isEmpty();
            count++;
        }
        assertThat(count).isEqualTo(6);
        assertThat(values).containsPattern("\n  datastoreEcphoria:\n    tls: false\n");
        String yml = Files.readString(Path.of(System.getProperty("basedir", ".")).resolve("src/main/resources/application.yml"));
        assertThat(yml).contains("tls: ${GRAAL_DATASTORE_ECPHORIA_TLS:false}");
        // The image build on main clones the repository PARTIALLY (backend, values.yaml, api-deployment.yaml: list of the
        // operator's pipeline): the ConfigMap template is not there. What precedes is checked there anyway; the
        // rendering of the key is reread where the whole chart is present (PR check, workstation).
        Path configmapFile = chart.resolve("templates/api-configmap.yaml");
        assumeTrue(Files.exists(configmapFile), "no " + configmapFile + " (partial clone)");
        String configmap = Files.readString(configmapFile);
        assertThat(configmap).contains("\"ecphoria\" \"ECPHORIA\"").contains("GRAAL_DATASTORE_{{ $item_name }}_IMAGE")
                .contains("GRAAL_DATASTORE_ECPHORIA_TLS: \"true\"").contains("if and .Values.api.datastoreEcphoria .Values.api.datastoreEcphoria.tls");
    }

    private static String withoutRegistry(String image) {
        return image.substring(image.indexOf('/') + 1);
    }

    @Test
    @DisplayName("the dev and prod values carry the pinned images of the tests, identical between them")
    void devAndProdValuesArePinned() throws IOException {
        for (String env : List.of("dev", "prod")) {
            Path sourceFile = operatorDir().resolve("deploy/graal/values-" + env + ".yaml");
            // Operator profile: it lives in THEIR deployment repository (GRAAL_OPERATOR_DIR, by default
            // ../lacydon-deploy next to the clone). Absent (CI, published tree), the check has nothing to reread.
            assumeTrue(Files.exists(sourceFile), "no " + sourceFile + " (GRAAL_OPERATOR_DIR)");
            String values = Files.readString(sourceFile);
            chartKeys().forEach((key, image) -> {
                assertThat(image).as(key).matches(PINNED);
                Matcher m = Pattern.compile("\\n\\s+" + key + ": \"([^\"]*)\"").matcher(values.substring(values.indexOf("datastoreImages:")));
                assertThat(m.find()).as(env + ": api.datastoreImages." + key).isTrue();
                // The tests' registry is neutral (registry.example.com): the operator has their own. All the rest, repository,
                // tag and digest, must be the same.
                assertThat(m.group(1)).as(env + ": " + key).matches(PINNED);
                assertThat(withoutRegistry(m.group(1))).as(env + ": " + key).isEqualTo(withoutRegistry(image));
            });
        }
    }

    @Test
    @DisplayName("the image rule accepts the pinned form, the version is read from the tag; outside the allowed registries: refused")
    void pinnedImagesAreServedAndReadable() {
        assertThat(new QdrantEngine(DataStoreTestImages.QDRANT, true).unavailable()).isNull();
        assertThat(new QdrantEngine(DataStoreTestImages.QDRANT, true).version()).isEqualTo("v1.15.5");
        assertThat(new OpenSearchEngine(DataStoreTestImages.OPENSEARCH).unavailable()).isNull();
        assertThat(new OpenSearchEngine(DataStoreTestImages.OPENSEARCH).version()).isEqualTo("2.19.3");
        Neo4jEngine neo4j = new Neo4jEngine(DataStoreTestImages.NEO4J, DataStoreTestImages.NEO4J_ENTERPRISE);
        assertThat(neo4j.unavailable()).isNull();
        assertThat(neo4j.version()).isEqualTo("5.26");
        assertThat(Neo4jEngine.version(DataStoreTestImages.NEO4J_ENTERPRISE)).isEqualTo("5.26");
        assertThat(new MilvusEngine(DataStoreTestImages.MILVUS).unavailable()).isNull();
        assertThat(new MilvusEngine(DataStoreTestImages.MILVUS).version()).isEqualTo("v2.5.18");
        assertThat(new EcphoriaEngine(DataStoreTestImages.ECPHORIA).unavailable()).isNull();
        assertThat(new EcphoriaEngine(DataStoreTestImages.ECPHORIA).version()).isEqualTo("0.3.1-memory");

        String digest = DataStoreTestImages.OPENSEARCH.substring(DataStoreTestImages.OPENSEARCH.indexOf('@'));
        OpenSearchEngine outside = new OpenSearchEngine("docker.io/opensearchproject/opensearch:2.19.3" + digest);
        outside.setImageRegistries("registry.example.com/");
        assertThat(outside.unavailable()).contains(EngineImages.IMAGE_REGISTRIES);
        QdrantEngine inside = new QdrantEngine(DataStoreTestImages.QDRANT, true);
        inside.setImageRegistries("registry.example.com/");
        assertThat(inside.unavailable()).isNull();
        assertThat(new QdrantEngine("bad image", true).unavailable()).contains("not an image reference");
    }
}
