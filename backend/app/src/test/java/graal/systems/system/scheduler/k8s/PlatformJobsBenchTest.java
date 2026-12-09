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
import graal.systems.system.CompareOptions;
import graal.systems.system.DataConnection;
import graal.systems.system.ExternalKafkaOptions;
import graal.systems.system.HadoopAssessOptions;
import graal.systems.system.HdfsCopyOptions;
import graal.systems.system.IcebergMigrationOptions;
import graal.systems.system.KafkaMirrorOptions;
import graal.systems.system.Options;
import graal.systems.system.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Banc des cinq types de PLATEFORME de l'ADR 0105 ({@code hadoop-assess}, {@code hdfs-copy}, {@code iceberg-migration},
 * {@code compare}, {@code kafka-mirror}) : le modèle de chaque run est calculé par le MÊME code que l'ordonnanceur au
 * lancement ({@code *Sources.build}) depuis des connexions qui désignent les services du banc
 * ({@code dev/smoke/types-plateforme-banc.sh} : Hadoop, métastore Hive, deux Kafka, S3), puis rendu par le MÊME gabarit
 * {@code <type>.run.sh.yaml.ftl}. Le {@code configmap.yaml} obtenu est exécuté dans l'image de runtime en conditions de
 * pod par {@code dev/smoke/exemples/run-example.sh}.
 *
 * <p>Sauté sans {@code -Dbench.platform.out=<dossier>}. Les noms d'hôte du banc se changent par
 * {@code -Dbench.<rôle>=hôte} (rôles : {@code nn}, {@code rm}, {@code hms}, {@code kafka-a}, {@code kafka-b},
 * {@code s3}).</p>
 */
class PlatformJobsBenchTest {

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());

    private static String host(String role) {
        return System.getProperty("bench." + role, role);
    }

    private static DataConnection connection(String id, String type, Consumer<DataConnection> setup) {
        DataConnection c = new DataConnection();
        c.setId(id);
        c.setType(type);
        c.setProjectId("banc");
        setup.accept(c);
        return c;
    }

    private static Stream kafka(String id, String role) {
        ExternalKafkaOptions options = new ExternalKafkaOptions();
        options.setBootstrapServers(List.of(host(role) + ":9092"));
        options.setSecurityProtocol("PLAINTEXT");
        Stream stream = new Stream();
        stream.setId(id);
        stream.setOptions(options);
        return stream;
    }

    @Test
    void rendersTheRunScriptOfEveryPlatformJob() throws IOException {
        String dir = System.getProperty("bench.platform.out");
        Assumptions.assumeTrue(dir != null && !dir.isBlank(), "-Dbench.platform.out absent : banc des types de plateforme sauté");
        Path out = Path.of(dir);
        Map<String, DataConnection> byId = new LinkedHashMap<>();
        byId.put("conn-rm", connection("conn-rm", DataConnection.HTTP, c -> c.setBaseUrl("http://" + host("rm") + ":8088/")));
        byId.put("conn-nn", connection("conn-nn", DataConnection.HDFS, c -> {
            c.setHost(host("nn"));
            c.setPort(9870);
            c.setRpcPort(8020);
            c.setUsername("hadoop");
        }));
        // -Dbench.hive.version=4 : un métastore Hive 4.x, que les runs lisent avec le client 3.1.3 isolé de spark-py.
        String hiveVersion = System.getProperty("bench.hive.version");
        byId.put("conn-hms", connection("conn-hms", DataConnection.HIVE_METASTORE, c -> {
            c.setHost(host("hms"));
            c.setPort(9083);
            c.setHiveVersion(hiveVersion == null || hiveVersion.isBlank() ? null : hiveVersion.strip());
        }));
        List<String> rendered = new ArrayList<>();

        HadoopAssessOptions assess = new HadoopAssessOptions();
        assess.setResourceManagerConnectionId("conn-rm");
        assess.setHdfsConnectionId("conn-nn");
        assess.setHdfsPaths(List.of("/data"));
        assess.setConnections(List.of("conn-rm", "conn-nn"));
        rendered.add(write(out, "hadoop-assess", "hadoop-assess.run.sh.yaml.ftl", assess, root -> root.put(HadoopAssessSources.MODEL,
                HadoopAssessSources.json(HadoopAssessSources.build(assess, byId, "banc")))));

        HdfsCopyOptions copy = new HdfsCopyOptions();
        copy.setHdfsConnectionId("conn-nn");
        copy.setSources(List.of("/data/raw", "/data/ref"));
        copy.setTarget("s3a://banc-hdfs/copie");
        copy.setConnections(List.of("conn-nn"));
        rendered.add(write(out, "hdfs-copy", "hdfs-copy.run.sh.yaml.ftl", copy, root -> {
            Map<String, Object> model = HdfsCopySources.build(copy, byId, "banc");
            root.put(HdfsCopySources.MODEL, model);
            root.put(HdfsCopySources.CONF_MODEL, model.get("conf"));
            s3(root);
        }));

        IcebergMigrationOptions migration = new IcebergMigrationOptions();
        migration.setMetastoreConnectionId("conn-hms");
        migration.setTables(List.of("ventes.commandes", "ventes.clients"));
        migration.setConnections(List.of("conn-hms"));
        rendered.add(write(out, "iceberg-migration", "iceberg-migration.run.sh.yaml.ftl", migration,
                root -> root.put(IcebergMigrationSources.MODEL, IcebergMigrationSources.build(migration, byId, "banc"))));
        // snapshot et add_files (2026-11-07) : la table Iceberg RÉFÉRENCE les fichiers Hive en place.
        for (String action : List.of("snapshot", "add_files")) {
            IcebergMigrationOptions procedure = new IcebergMigrationOptions();
            procedure.setMetastoreConnectionId("conn-hms");
            procedure.setTables(List.of("ventes.commandes"));
            procedure.setAction(action);
            procedure.setConnections(List.of("conn-hms"));
            rendered.add(write(out, "iceberg-migration-" + action, "iceberg-migration", "iceberg-migration.run.sh.yaml.ftl", procedure,
                    root -> root.put(IcebergMigrationSources.MODEL, IcebergMigrationSources.build(procedure, byId, "banc"))));
        }
        if (byId.get("conn-hms").hive4()) {
            IcebergMigrationOptions migrate = new IcebergMigrationOptions();
            migrate.setMetastoreConnectionId("conn-hms");
            migrate.setTables(List.of("ventes.commandes"));
            migrate.setAction("migrate");
            migrate.setAllowMigrate(true);
            migrate.setConnections(List.of("conn-hms"));
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> IcebergMigrationSources.build(migrate, byId, "banc"))
                    .hasMessageContaining("cannot read a Hive 4.x metastore");
        }

        CompareOptions compare = new CompareOptions();
        compare.setLeft("hive:ventes.commandes");
        compare.setRight("graal:lac.commandes");
        compare.setKeys(List.of("id"));
        compare.setMetastoreConnectionId("conn-hms");
        compare.setConnections(List.of("conn-hms"));
        rendered.add(write(out, "compare", "compare.run.sh.yaml.ftl", compare,
                root -> root.put(CompareSources.MODEL, CompareSources.build(compare, byId, "banc"))));

        KafkaMirrorOptions mirror = new KafkaMirrorOptions();
        mirror.setSourceStreamId("src");
        mirror.setTargetStreamId("dst");
        mirror.setTopics(List.of("ventes\\..*", "commandes"));
        mirror.setDurationSeconds(Integer.getInteger("bench.mirror.seconds", 60));
        // Le modèle des golden (TemplateModels.prepared) pose d'abord SON flux SASL, qui exige ce nom ; le flux du
        // banc (PLAINTEXT) le remplace ensuite et ne le lit pas.
        mirror.setSourcePasswordEnv("KAFKA_SRC_PASSWORD");
        rendered.add(write(out, "kafka-mirror", "kafka-mirror.run.sh.yaml.ftl", mirror,
                root -> root.put(KafkaMirrorSources.MODEL, KafkaMirrorSources.build(mirror, kafka("src", "kafka-a"), kafka("dst", "kafka-b")))));

        System.out.println("[types de plateforme] rendus : " + rendered);
        assertThat(rendered).hasSize(7);
    }

    /** S3A du bucket du run, comme {@link HadoopS3Access} : endpoint du banc, clés par l'environnement (Secret du run). */
    private static void s3(Map<String, Object> root) {
        String endpoint = "http://" + host("s3") + ":8333";
        root.put("lowcodeS3", true);
        root.put("lowcodeS3Endpoint", endpoint);
        root.put(HadoopS3Access.MODEL, HadoopS3Access.properties(
                new LowCodeS3Credentials.Resolved("non-rendue", "non-rendue", endpoint, null, null)));
    }

    private String write(Path out, String type, String template, Options options, Consumer<Map<String, Object>> model)
            throws IOException {
        return write(out, type, type, template, options, model);
    }

    /** {@code name} : le dossier du rendu (un même type peut être rendu plusieurs fois, une action par dossier). */
    private String write(Path out, String name, String type, String template, Options options, Consumer<Map<String, Object>> model)
            throws IOException {
        options.setDockerImage("registry.example.com/graal-runtime/" + type + ":banc");
        options.setInstanceType(TemplateModels.INSTANCE_TYPE);
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(options));
        model.accept(root);
        String yaml = this.renderer.renderFromTemplateAsString(template, root);
        Path target = out.resolve(name);
        Files.createDirectories(target);
        Files.writeString(target.resolve("configmap.yaml"), yaml, StandardCharsets.UTF_8);
        Files.writeString(target.resolve("type"), type, StandardCharsets.UTF_8);
        return name;
    }
}
