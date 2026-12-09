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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Banc K0 (ADR 0114, 2026-11-08) : un job {@code spark} kerbérisé restait en authentification simple — l'UGI de Hadoop lit
 * {@code hadoop.security.authentication} dans le {@code core-site.xml} de {@code HADOOP_CONF_DIR} avant la conf
 * {@code spark.hadoop.*}. Le run qui porte un ticket reçoit donc un {@code core-site.xml} qui la fixe à {@code kerberos},
 * en complétant celui de l'image sans le remplacer. Le script rendu est exécuté par bash.
 */
class KerberosHadoopConfTest {

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());

    private Map<String, Object> kerberos(Map<String, Object> root) {
        Map<String, Object> copy = new HashMap<>(root);
        copy.put(KerberosConnections.MODEL, Map.of("principal", "run/p1@ENERGIE-DEMO.GRAAL",
                "krb5Conf", KerberosConnections.krb5Conf("ENERGIE-DEMO.GRAAL", List.of("kdc.ns.svc.cluster.local:88"))));
        return copy;
    }

    private static final Path BASH = Path.of("/bin/bash");

    /**
     * Le script rendu, joué par bash dans un environnement VIDÉ (comme ShellInjectionTemplatesTest) : en CI, un
     * environnement hérité faisait attendre le script jusqu'au délai. Entrée sur /dev/null, sortie dans un fichier.
     */
    private String run(String script, Path tmp, Path hadoopConf) throws Exception {
        assumeTrue(Files.isExecutable(BASH), "bash absent");
        Path file = tmp.resolve("k.sh");
        Path out = tmp.resolve("k.out");
        Files.writeString(file, script + "\nprintf 'CONF=%s\\n' \"$HADOOP_CONF_DIR\"\ncat \"$HADOOP_CONF_DIR/core-site.xml\"\n");
        ProcessBuilder pb = new ProcessBuilder(BASH.toString(), "-eu", file.toString()).directory(tmp.toFile())
                .redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")))
                .redirectOutput(out.toFile()).redirectErrorStream(true);
        pb.environment().clear();
        pb.environment().put("PATH", "/usr/local/bin:/usr/bin:/bin");
        pb.environment().put("HOME", tmp.toString());
        pb.environment().put("LANG", "C.UTF-8");
        pb.environment().put("TMPDIR", tmp.toString());
        pb.environment().put("GRAAL_KRB5_PRINCIPAL", "run/p1@ENERGIE-DEMO.GRAAL");
        pb.environment().put("HADOOP_CONF_DIR", hadoopConf.toString());
        Process p = pb.start();
        boolean done = p.waitFor(60, TimeUnit.SECONDS);
        if (!done) {
            p.destroyForcibly();
        }
        String text = Files.exists(out) ? Files.readString(out, StandardCharsets.UTF_8) : "";
        assertThat(done).as("le script se termine ; sortie : " + text).isTrue();
        assertThat(p.exitValue()).as(text).isZero();
        return text;
    }

    @Test
    @DisplayName("spark.run.sh : avec un ticket, le core-site.xml du run fixe kerberos ; sans, rien ne change")
    void sparkRunCarriesTheCoreSiteOnlyWithAKerberosTicket() {
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("spark")));
        String with = this.renderer.renderFromTemplateAsString("spark.run.sh.ftl", kerberos(root));
        assertThat(with).contains("graal-krb5-hadoop-conf").contains("export HADOOP_CONF_DIR=\"$graal_hadoop_conf\"");
        assertThat(with.indexOf("export HADOOP_CONF_DIR")).isLessThan(with.indexOf("/opt/spark/bin/spark-submit"));
        String without = this.renderer.renderFromTemplateAsString("spark.run.sh.ftl", root);
        assertThat(without).doesNotContain("graal-krb5-hadoop-conf");
    }

    @Test
    @DisplayName("sans core-site.xml dans l'image : il est écrit, en kerberos")
    void aCoreSiteIsWritten(@TempDir Path tmp) throws Exception {
        String script = this.renderer.renderFromTemplateAsString("kerberos.hadoop.sh.ftl", kerberos(Map.of()));
        String out = run(script, tmp, tmp.resolve("absent"));
        assertThat(out).contains("CONF=" + tmp.resolve("graal-krb5-hadoop-conf"))
                .contains("<name>hadoop.security.authentication</name><value>kerberos</value>");
    }

    @Test
    @DisplayName("le core-site.xml de l'image est complété, ses propriétés gardées, l'original intact")
    void theImageCoreSiteIsCompleted(@TempDir Path tmp) throws Exception {
        Path image = Files.createDirectories(tmp.resolve("image-conf"));
        String original = "<?xml version=\"1.0\"?>\n<configuration>\n  <property><name>fs.defaultFS</name><value>hdfs://nn:8020</value></property>\n</configuration>\n";
        Files.writeString(image.resolve("core-site.xml"), original);
        Files.writeString(image.resolve("hdfs-site.xml"), "<configuration/>\n");
        String script = this.renderer.renderFromTemplateAsString("kerberos.hadoop.sh.ftl", kerberos(Map.of()));
        String out = run(script, tmp, image);
        assertThat(out).contains("<name>fs.defaultFS</name>").contains("<name>hadoop.security.authentication</name><value>kerberos</value>");
        assertThat(Files.readString(image.resolve("core-site.xml"))).isEqualTo(original);
        assertThat(tmp.resolve("graal-krb5-hadoop-conf/hdfs-site.xml")).exists();
    }

    private Map<String, Object> kerberosWithNamenode(Map<String, Object> root) {
        Map<String, Object> copy = new HashMap<>(root);
        Map<String, Object> model = new HashMap<>();
        model.put("principal", "run/p1@ENERGIE-DEMO.GRAAL");
        model.put("krb5Conf", KerberosConnections.krb5Conf("ENERGIE-DEMO.GRAAL", List.of("kdc.ns.svc.cluster.local:88")));
        model.put("namenodes", List.of("hdfs://nn.ns.svc.cluster.local:8020"));
        model.put("namenodePrincipal", "nn/_HOST@ENERGIE-DEMO.GRAAL");
        copy.put(KerberosConnections.MODEL, model);
        return copy;
    }

    @Test
    @DisplayName("K1 : le principal du namenode est ajouté au core-site.xml, une seule fois, sauf si l'image le fixe")
    void theNamenodePrincipalIsAdded(@TempDir Path tmp) throws Exception {
        String script = this.renderer.renderFromTemplateAsString("kerberos.hadoop.sh.ftl", kerberosWithNamenode(Map.of()));
        String out = run(script, tmp, tmp.resolve("absent"));
        assertThat(out).contains("<name>hadoop.security.authentication</name><value>kerberos</value>")
                .contains("<name>dfs.namenode.kerberos.principal</name><value>nn/_HOST@ENERGIE-DEMO.GRAAL</value>");
        assertThat(out.split("dfs.namenode.kerberos.principal<", -1)).hasSize(2);
        // Le SASL du transfert de blocs et du RPC : le client accepte les trois niveaux, le serveur choisit le sien.
        assertThat(out).contains("<name>dfs.data.transfer.protection</name><value>privacy,integrity,authentication</value>",
                "<name>hadoop.rpc.protection</name><value>privacy,integrity,authentication</value>");
        // Sans connexion hdfs kerbérisée (ticket pour Kafka seulement) : ni principal ni protection.
        Path sansHdfs = Files.createDirectories(tmp.resolve("sans-hdfs"));
        String kafka = run(this.renderer.renderFromTemplateAsString("kerberos.hadoop.sh.ftl", kerberos(Map.of()))
                .replace("${TMPDIR:-/tmp}", sansHdfs.toString()), tmp, tmp.resolve("absent"));
        assertThat(kafka).doesNotContain("protection").doesNotContain("dfs.namenode.kerberos.principal");

        Path image = Files.createDirectories(tmp.resolve("image-conf"));
        Files.writeString(image.resolve("core-site.xml"), "<?xml version=\"1.0\"?>\n<configuration/>\n");
        Files.writeString(image.resolve("hdfs-site.xml"),
                "<configuration><property><name>dfs.namenode.kerberos.principal</name><value>nn/nn@CORP</value></property>"
                        + "<property><name>dfs.data.transfer.protection</name><value>privacy</value></property></configuration>\n");
        Path second = Files.createDirectories(tmp.resolve("second"));
        String kept = run(script.replace("${TMPDIR:-/tmp}", second.toString()), tmp, image);
        // <configuration/> vide rouvert : la méthode y est ajoutée ; le principal de l'image (hdfs-site.xml) est gardé.
        assertThat(kept).contains("<name>hadoop.security.authentication</name><value>kerberos</value>")
                .doesNotContain("nn/_HOST@ENERGIE-DEMO.GRAAL").contains("fixe déjà dfs.namenode.kerberos.principal")
                // la protection du transfert de blocs fixée par l'image est gardée ; celle du RPC, absente, est ajoutée.
                .doesNotContain("<name>dfs.data.transfer.protection</name><value>privacy,integrity,authentication</value>")
                .contains("<name>hadoop.rpc.protection</name><value>privacy,integrity,authentication</value>");
    }

    @Test
    @DisplayName("Beam : fs.defaultFS = le premier namenode cité (sinon « No filesystem found for scheme hdfs »), gardé si l'image le fixe ; pas pour les autres moteurs")
    void beamGetsTheDefaultFileSystemOfTheCitedNamenode(@TempDir Path tmp) throws Exception {
        String beam = this.renderer.renderFromTemplateAsString("kerberos.hadoop.sh.ftl", kerberosWithNamenode(Map.of("jobType", "beam")));
        String out = run(beam, tmp, tmp.resolve("absent"));
        assertThat(out).contains("<name>fs.defaultFS</name><value>hdfs://nn.ns.svc.cluster.local:8020</value>")
                .contains("<name>hadoop.security.authentication</name><value>kerberos</value>");
        assertThat(out.split("fs.defaultFS<", -1)).hasSize(2);

        // L'image (ou le run) le fixe : gardé, et dit.
        Path image = Files.createDirectories(tmp.resolve("image-conf"));
        Files.writeString(image.resolve("core-site.xml"),
                "<?xml version=\"1.0\"?>\n<configuration>\n  <property><name>fs.defaultFS</name><value>hdfs://corp-nn:8020</value></property>\n</configuration>\n");
        Path second = Files.createDirectories(tmp.resolve("second"));
        String kept = run(beam.replace("${TMPDIR:-/tmp}", second.toString()), tmp, image);
        assertThat(kept).contains("hdfs://corp-nn:8020").doesNotContain("hdfs://nn.ns.svc.cluster.local:8020")
                .contains("fixe déjà fs.defaultFS");

        // Un autre moteur (spark, jvm) : jamais de fs.defaultFS posé par graal.
        for (String type : List.of("spark", "spring-batch")) {
            String autre = this.renderer.renderFromTemplateAsString("kerberos.hadoop.sh.ftl", kerberosWithNamenode(Map.of("jobType", type)));
            assertThat(autre).as(type).doesNotContain("fs.defaultFS");
        }
        // Beam sans connexion hdfs kerbérisée (ticket pour Kafka seulement) : rien.
        assertThat(this.renderer.renderFromTemplateAsString("kerberos.hadoop.sh.ftl", kerberos(Map.of("jobType", "beam"))))
                .doesNotContain("fs.defaultFS");
    }

    /** Chaque moteur de la seconde partie de K1 exécute le script AVANT son lancement, et seulement avec un ticket. */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0} : core-site.xml kerbérisé avant « {2} »")
    @org.junit.jupiter.params.provider.CsvSource({
            "hive, hive.run.sh.ftl, /opt/spark/bin/spark-sql",
            "hive-distribue, hive.run.sh.ftl, /opt/spark/bin/spark-sql",
            "apachesqoop, sqoop.run.sh.ftl, spark-submit",
            "compare, compare.run.sh.ftl, /opt/spark/bin/spark-submit",
            "iceberg-migration, iceberg-migration.run.sh.ftl, /opt/spark/bin/spark-submit",
            "flink, flink.run.sh.ftl, /opt/flink/bin/flink run",
            "flink-standalone, flink.run.sh.ftl, /opt/flink/bin/flink run",
            "spring-batch, jvm.run.sh.ftl, java -Xmx",
            "beam, jvm.run.sh.ftl, java -Xmx",
            "apachemapreduce, hadoop.jar.run.sh.ftl, /opt/hadoop/bin/hadoop jar",
            "apachehadoop, hadoop.jar.run.sh.ftl, /opt/hadoop/bin/hadoop jar"})
    void everyEngineWritesTheKerberizedConfBeforeItStarts(String type, String template, String launch) {
        Map<String, Object> root = TemplateTypes.withJobType(TemplateModels.prepared(TemplateModels.job(TemplateModels.options(type))));
        String with = this.renderer.renderFromTemplateAsString(template, kerberosWithNamenode(root));
        assertThat(with).contains("graal-krb5-hadoop-conf", "dfs.namenode.kerberos.principal",
                "<name>hadoop.kerberos.kinit.command</name><value>/bin/true</value>");
        int conf = with.lastIndexOf("export HADOOP_CONF_DIR=\"$graal_hadoop_conf\"");
        assertThat(conf).isPositive().isLessThan(with.indexOf(launch));
        // hadoop jar : APRÈS hadoop.env.sh, qui repose HADOOP_CONF_DIR sur la configuration de l'image ou du run.
        if (template.startsWith("hadoop.jar")) {
            assertThat(with.indexOf("export HADOOP_CONF_DIR=/opt/hadoop/etc/hadoop")).isLessThan(conf);
        }
        if (template.equals("jvm.run.sh.ftl")) {
            assertThat(with).contains("CP=\"$CP:$GRAAL_HADOOP_CONF_DIR\"");
        }
        if (template.equals("flink.run.sh.ftl")) {
            assertThat(with).contains("-Dsecurity.kerberos.login.use-ticket-cache=true", "-Dsecurity.delegation.tokens.enabled=false");
        }
        String without = this.renderer.renderFromTemplateAsString(template, root);
        assertThat(without).doesNotContain("graal-krb5-hadoop-conf").doesNotContain("security.kerberos").doesNotContain("GRAAL_HADOOP_CONF_DIR");
    }

    @Test
    @DisplayName("K1 : JobManager et TaskManagers du cluster Flink écrivent le core-site.xml et se connectent par le cache")
    void flinkClusterMembersUseTheirTicket() {
        Map<String, Object> root = TemplateTypes.withJobType(TemplateModels.prepared(TemplateModels.job(TemplateModels.options("flink-standalone"))));
        root.put("runCredentialsSecret", "key-run-credentials");
        String with = this.renderer.renderFromTemplateAsString("flink.cluster.configmap.yaml.ftl", kerberosWithNamenode(root));
        for (String script : with.split("taskmanager.sh: \\|-")) {
            assertThat(script).contains("graal-krb5-hadoop-conf", "hadoop.kerberos.kinit.command", "-D security.kerberos.login.use-ticket-cache=true",
                    "-D security.delegation.tokens.enabled=false");
            assertThat(script.indexOf("export HADOOP_CONF_DIR=\"$graal_hadoop_conf\"")).isLessThan(script.indexOf("exec /opt/flink/bin/"));
        }
        root.remove("runCredentialsSecret");
        assertThat(this.renderer.renderFromTemplateAsString("flink.cluster.configmap.yaml.ftl", root)).doesNotContain("security.kerberos");
    }

    /**
     * Banc de nuit du 2026-11-28 (ADR 0114, précision du 2026-12-04) : le « TGT Renewer » de l'UGI (Hadoop 3.4.2/3.4.3,
     * UserGroupInformation.TicketCacheRenewalRunnable) joue {@code <hadoop.kerberos.kinit.command> -R} sur le cache monté
     * en LECTURE SEULE et journalise un WARN « Exception encountered while running the renewal command » par essai. Avec
     * le cache du sidecar krb5-renew, la commande est {@code /bin/true} : le fil réussit sans écrire et relit le cache
     * (reloginFromTicketCache). La commande posée est jouée ici telle que Hadoop la lance (avec {@code -R}).
     */
    @Test
    @DisplayName("cache du sidecar : hadoop.kerberos.kinit.command = /bin/true (une fois), sauf si l'image la fixe ; rien sous jetons de délégation")
    void theUgiRenewerDoesNotRunKinitOnTheReadOnlyCache(@TempDir Path tmp) throws Exception {
        String script = this.renderer.renderFromTemplateAsString("kerberos.hadoop.sh.ftl", kerberosWithNamenode(Map.of()));
        String out = run(script, tmp, tmp.resolve("absent"));
        assertThat(out).contains("<name>hadoop.kerberos.kinit.command</name><value>/bin/true</value>")
                .contains("<name>hadoop.security.authentication</name><value>kerberos</value>");
        assertThat(out.split("hadoop.kerberos.kinit.command<", -1)).hasSize(2);
        // La commande telle que l'UGI la lance (Shell.execCommand(kinitCmd, "-R")) : code 0, rien écrit.
        String command = out.replaceAll("(?s).*<name>hadoop.kerberos.kinit.command</name><value>([^<]+)</value>.*", "$1");
        assumeTrue(Files.isExecutable(Path.of(command)), command + " absent du poste");
        Process renew = new ProcessBuilder(command, "-R").redirectErrorStream(true).start();
        assertThat(renew.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat(renew.exitValue()).isZero();
        assertThat(renew.getInputStream().readAllBytes()).isEmpty();

        // L'image (ou le run) la fixe : gardée, et dit.
        Path image = Files.createDirectories(tmp.resolve("image-conf"));
        Files.writeString(image.resolve("core-site.xml"),
                "<configuration><property><name>hadoop.kerberos.kinit.command</name><value>/usr/bin/kinit</value></property></configuration>\n");
        Path second = Files.createDirectories(tmp.resolve("second"));
        String kept = run(script.replace("${TMPDIR:-/tmp}", second.toString()), tmp, image);
        assertThat(kept).contains("<value>/usr/bin/kinit</value>").doesNotContain("/bin/true")
                .contains("fixe déjà hadoop.kerberos.kinit.command");

        // Jetons de délégation (lot K3b) : ni ticket ni cache, aucun fil de renouvellement à faire taire.
        Map<String, Object> tokens = new HashMap<>();
        tokens.put(KerberosConnections.MODEL, Map.of("principal", "run/p1@ENERGIE-DEMO.GRAAL", "delegationTokens", true,
                "krb5Conf", KerberosConnections.krb5Conf("ENERGIE-DEMO.GRAAL", List.of("kdc.ns.svc.cluster.local:88"))));
        assertThat(this.renderer.renderFromTemplateAsString("kerberos.hadoop.sh.ftl", tokens))
                .doesNotContain("hadoop.kerberos.kinit.command");
    }

    @Test
    @DisplayName("un core-site.xml qui fixe déjà la méthode est gardé tel quel")
    void anExplicitChoiceIsKept(@TempDir Path tmp) throws Exception {
        Path image = Files.createDirectories(tmp.resolve("image-conf"));
        Files.writeString(image.resolve("core-site.xml"),
                "<configuration><property><name>hadoop.security.authentication</name><value>kerberos</value></property></configuration>\n");
        String script = this.renderer.renderFromTemplateAsString("kerberos.hadoop.sh.ftl", kerberos(Map.of()));
        String out = run(script, tmp, image);
        assertThat(out.split("hadoop.security.authentication", -1)).hasSize(3);
    }
}
