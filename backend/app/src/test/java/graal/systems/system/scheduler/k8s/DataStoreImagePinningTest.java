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
 * Images des magasins gérés (ADR 0120 ; revue de sécurité du 2026-11-14, constat 9 ; DP-1 du 2026-11-12). Le code
 * principal n'a AUCUN défaut ({@code application.yml} : vide = 501) ; l'exploitant les pose dans les valeurs de son
 * chart ({@code api.datastoreImages}), ÉPINGLÉES par digest, l'étiquette restant lisible. La règle d'image accepte
 * cette forme, et refuse une image hors des registres admis ({@code graal.datawarehouse.managed.image-registries}).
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
        return images;
    }

    /**
     * Le dépôt de déploiement de l'exploitant : propriété système {@code graal.exploitant.dir}, sinon variable
     * {@code GRAAL_EXPLOITANT_DIR}, sinon {@code ../lacydon-deploy} à côté de la racine du dépôt.
     */
    static Path exploitantDir() {
        String dir = System.getProperty("graal.exploitant.dir", System.getenv("GRAAL_EXPLOITANT_DIR"));
        Path racine = Path.of(System.getProperty("basedir", ".")).resolve("../..").toAbsolutePath().normalize();
        return dir == null || dir.isBlank() ? racine.resolve("../lacydon-deploy").normalize() : racine.resolve(dir).normalize();
    }

    @Test
    @DisplayName("application.yml n'a aucune image par défaut (DP-1) : vide = 501 datastore.<engine>")
    void applicationYmlHasNoDefaultImage() throws IOException {
        String yml = Files.readString(Path.of(System.getProperty("basedir", ".")).resolve("src/main/resources/application.yml"));
        for (String variable : List.of("QDRANT", "OPENSEARCH", "NEO4J", "NEO4J_ENTERPRISE", "MILVUS")) {
            Matcher m = Pattern.compile("\\$\\{GRAAL_DATASTORE_" + variable + "_IMAGE:([^}]*)}").matcher(yml);
            assertThat(m.find()).as(variable + " dans application.yml").isTrue();
            assertThat(m.group(1)).as(variable).isEmpty();
        }
        assertThat(new QdrantEngine("", true).unavailable()).contains("is empty");
        assertThat(new MilvusEngine(null).unavailable()).contains("is empty");
    }

    @Test
    @DisplayName("les valeurs de dev et de prod portent les images épinglées des tests, identiques entre elles")
    void devAndProdValuesArePinned() throws IOException {
        for (String env : List.of("dev", "prod")) {
            Path fichier = exploitantDir().resolve("deploy/graal/values-" + env + ".yaml");
            // Profil de l'exploitant : il vit dans SON dépôt de déploiement (GRAAL_EXPLOITANT_DIR, par défaut
            // ../lacydon-deploy à côté du clone). Absent (CI, arbre publié), le contrôle n'a rien à relire.
            assumeTrue(Files.exists(fichier), "pas de " + fichier + " (GRAAL_EXPLOITANT_DIR)");
            String values = Files.readString(fichier);
            chartKeys().forEach((key, image) -> {
                assertThat(image).as(key).matches(PINNED);
                Matcher m = Pattern.compile("\\n\\s+" + key + ": \"([^\"]*)\"").matcher(values.substring(values.indexOf("datastoreImages:")));
                assertThat(m.find()).as(env + " : api.datastoreImages." + key).isTrue();
                assertThat(m.group(1)).as(env + " : " + key).isEqualTo(image);
            });
        }
    }

    @Test
    @DisplayName("la règle d'image accepte la forme épinglée, la version se lit sur l'étiquette ; hors des registres admis : refusée")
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
