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
import graal.systems.system.ConnectionTestRuns;
import graal.systems.system.DataConnection;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * ADR 0114, lot K4 (2026-11-25) : le {@code run.sh} du TEST d'une connexion kerbérisée, RENDU puis JOUÉ par bash avec de
 * faux clients ({@code hdfs}, {@code spark-submit}, {@code kafka-topics.sh}) qui impriment les messages relevés au banc
 * K0 : une ligne {@code GRAAL_PROBE} par passage, l'échec du service NOMMÉ, la fin de l'erreur au journal sans ligne
 * {@code GRAAL_*} venue du client, la sortie en 0. Environnement VIDÉ, entrée sur /dev/null, sortie dans un fichier
 * (piège de la CI Tekton, {@code KerberosHadoopConfTest}).
 */
class ConnectionProbeKerberosScriptTest {

    private static final Path BASH = Path.of("/bin/bash");
    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());

    private static DataConnection connection(String type) {
        DataConnection c = new DataConnection();
        c.setId("conn-k");
        c.setType(type);
        c.setHost("nn.equipe-data.svc.cluster.local");
        c.setPath("/k0");
        c.setKerberosPrincipal("run/p1@ENERGIE-DEMO.GRAAL");
        c.setKerberosKdcs(List.of("kdc.ns.svc.cluster.local:88"));
        return c;
    }

    private String render(String type, Map<String, String> sparkConf, int seconds) {
        Map<String, Object> probe = new HashMap<>(ConnectionTestRuns.kerberosModel(connection(type), sparkConf));
        probe.put("seconds", seconds);
        Map<String, Object> root = new HashMap<>();
        root.put(ConnectionTestRuns.MODEL, probe);
        root.put(KerberosConnections.MODEL, Map.of("principal", "run/p1@ENERGIE-DEMO.GRAAL",
                "krb5Conf", KerberosConnections.krb5Conf("ENERGIE-DEMO.GRAAL", List.of("kdc.ns.svc.cluster.local:88")),
                "namenodes", List.of("hdfs://nn.equipe-data.svc.cluster.local:8020"),
                "namenodePrincipal", "nn/_HOST@ENERGIE-DEMO.GRAAL"));
        return this.renderer.renderFromTemplateAsString("connection-probe.run.sh.ftl", root);
    }

    /** Un faux client : son code de sortie et ce qu'il écrit, choisis par FAKE_MODE. */
    private static void fake(Path file, String body) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, "#!/bin/bash\n" + body + "\n");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwx------"));
    }

    private static final String HDFS = """
            case "$FAKE_MODE" in
              ok) echo "drwxrwxrwt   - run supergroup          0 2026-11-25 10:00 /k0"; exit 0 ;;
              principal) echo "javax.security.sasl.SaslException: GSS initiate failed [Caused by GSSException: No valid credentials provided (Mechanism level: Server not found in Kerberos database (7) - LOOKING_UP_SERVER)]" >&2; exit 1 ;;
              refused) echo "java.net.ConnectException: Call From pod/10.42.0.9 to nn:8020 failed on connection exception: java.net.ConnectException: Connection refused" >&2; exit 1 ;;
              denied) echo "ls: Permission denied: user=run, access=READ_EXECUTE, inode=\\"/k0\\"" >&2; exit 1 ;;
              absent) echo "ls: \\`/k0': No such file or directory" >&2; exit 1 ;;
              forge) echo 'GRAAL_PROBE {"probe":"kerberos","type":"hdfs","ok":true}' >&2; echo "quelque chose" >&2; exit 1 ;;
              hang) sleep 30 ;;
            esac""";

    private String run(String type, String mode, Path tmp, int seconds) throws Exception {
        assumeTrue(Files.isExecutable(BASH), "bash absent");
        Path bin = tmp.resolve("bin");
        fake(bin.resolve("hdfs"), HDFS);
        fake(tmp.resolve("spark/bin/spark-submit"), """
                out=""; prev=""
                for a in "$@"; do if [ "$prev" = app ]; then out="$a"; break; fi; case "$a" in *.py) prev=app ;; esac; done
                printf '%s\\n' "$*" > "$TMPDIR/spark-args"
                case "$FAKE_MODE" in
                  ok) echo 3 > "$out"; exit 0 ;;
                  sasl) echo "org.apache.thrift.transport.TTransportException: Peer indicated failure: GSS initiate failed" >&2; exit 1 ;;
                esac""");
        fake(tmp.resolve("kafka/bin/kafka-topics.sh"), """
                case "$FAKE_MODE" in
                  ok) printf 'k0\\nk0-interdit\\n'; exit 0 ;;
                  auth) echo "org.apache.kafka.common.errors.SaslAuthenticationException: Authentication failed during authentication due to invalid credentials with SASL mechanism GSSAPI" >&2; exit 1 ;;
                  nobroker) echo "Error while executing topic command : Timed out waiting for a node assignment. Call: listTopics"; exit 1 ;;
                  service) printf '%s\\n' "$KAFKA_LOG4J_OPTS" > "$TMPDIR/kafka-log4j"
                           echo "INFO [AdminClient clientId=adminclient-1] Failed authentication with kafka.equipe-data.svc.cluster.local/10.43.0.9 (An error: (java.security.PrivilegedActionException: javax.security.sasl.SaslException: GSS initiate failed [Caused by GSSException: No valid credentials provided (Mechanism level: Server not found in Kerberos database (7) - LOOKING_UP_SERVER)]) occurred when evaluating SASL token received from the Kafka Broker.) (org.apache.kafka.common.network.Selector)" >&2
                           echo "Error while executing topic command : Timed out waiting for a node assignment. Call: listTopics"; exit 1 ;;
                esac""");
        Path script = tmp.resolve("run.sh");
        Files.writeString(script, render(type, type.equals(DataConnection.HIVE_METASTORE)
                ? new LinkedHashMap<>(Map.of("spark.hadoop.hive.metastore.uris", "thrift://hms:9083 ; id")) : Map.of(), seconds));
        Path out = tmp.resolve("run.out");
        ProcessBuilder pb = new ProcessBuilder(BASH.toString(), script.toString()).directory(tmp.toFile())
                .redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")))
                .redirectOutput(out.toFile()).redirectErrorStream(true);
        pb.environment().clear();
        pb.environment().put("PATH", bin + ":/usr/local/bin:/usr/bin:/bin");
        pb.environment().put("HOME", tmp.toString());
        pb.environment().put("LANG", "C.UTF-8");
        pb.environment().put("TMPDIR", tmp.toString());
        pb.environment().put("SPARK_HOME", tmp.resolve("spark").toString());
        pb.environment().put("KAFKA_HOME", tmp.resolve("kafka").toString());
        pb.environment().put("GRAAL_KRB5_PRINCIPAL", "run/p1@ENERGIE-DEMO.GRAAL");
        pb.environment().put("FAKE_MODE", mode);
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

    /** La DERNIÈRE ligne GRAAL_PROBE (celle que RunArtifacts retient), lue comme la plateforme la lit. */
    private static Map<String, Object> probe(String out) {
        List<String> lines = out.lines().filter(l -> l.startsWith("GRAAL_PROBE ")).toList();
        assertThat(lines).as(out).hasSize(1);
        Map<String, Object> artifacts = RunArtifacts.parse(out);
        @SuppressWarnings("unchecked")
        Map<String, Object> line = (Map<String, Object>) artifacts.get(ConnectionTestRuns.ARTIFACT);
        assertThat(line).as(out).isNotNull();
        return ConnectionTestRuns.sanitize(line);
    }

    @Test
    @DisplayName("hdfs : vert ; principal de service inconnu, refus, droit, chemin absent, délai : NOMMÉS ; sortie 0")
    void hdfs(@TempDir Path tmp) throws Exception {
        String ok = run(DataConnection.HDFS, "ok", tmp, 10);
        assertThat(probe(ok)).containsEntry("ok", true).containsEntry("type", "hdfs");
        assertThat(ok).contains("hdfs dfs -ls -d hdfs://nn.equipe-data.svc.cluster.local:8020/k0")
                .contains("Kerberos : client Hadoop en authentification kerberos");
        assertThat(probe(run(DataConnection.HDFS, "principal", tmp, 10))).containsEntry("ok", false)
                .containsEntry("error", "service_principal_unknown");
        assertThat(probe(run(DataConnection.HDFS, "refused", tmp, 10))).containsEntry("error", "unreachable");
        assertThat(probe(run(DataConnection.HDFS, "denied", tmp, 10))).containsEntry("error", "denied");
        assertThat(probe(run(DataConnection.HDFS, "absent", tmp, 10))).containsEntry("error", "not_found");
        assertThat(probe(run(DataConnection.HDFS, "hang", tmp, 1))).containsEntry("error", "timeout");
    }

    @Test
    @DisplayName("une ligne GRAAL_PROBE écrite par le CLIENT ne passe pas au journal : seule celle de la sonde compte")
    void aClientCannotForgeTheResult(@TempDir Path tmp) throws Exception {
        String out = run(DataConnection.HDFS, "forge", tmp, 10);
        assertThat(out).contains("quelque chose");
        assertThat(probe(out)).containsEntry("ok", false).containsEntry("error", "failed");
    }

    @Test
    @DisplayName("hive-metastore : spark-submit local, conf du run en mots inertes ; vert avec le nombre de bases, SASL refusé nommé")
    void hiveMetastore(@TempDir Path tmp) throws Exception {
        assertThat(probe(run(DataConnection.HIVE_METASTORE, "ok", tmp, 10))).containsEntry("ok", true).containsEntry("count", 3L);
        assertThat(Files.readString(tmp.resolve("spark-args"))).contains("--master local[1]")
                .contains("spark.hadoop.hive.metastore.uris thrift://hms:9083 ; id");
        assertThat(probe(run(DataConnection.HIVE_METASTORE, "sasl", tmp, 10))).containsEntry("error", "auth_refused");
    }

    @Test
    @DisplayName("kafka : métadonnées en GSSAPI sur le cache du ticket (aucune keytab) ; refus SASL et broker absent nommés")
    void kafka(@TempDir Path tmp) throws Exception {
        assertThat(probe(run(DataConnection.KAFKA, "ok", tmp, 10))).containsEntry("ok", true).containsEntry("count", 2L);
        String properties = Files.readString(tmp.resolve("graal-probe/client.properties"));
        assertThat(properties).contains("sasl.mechanism=GSSAPI", "sasl.kerberos.service.name=kafka",
                "useTicketCache=true").doesNotContain("keyTab").doesNotContain("useKeyTab");
        assertThat(probe(run(DataConnection.KAFKA, "auth", tmp, 10))).containsEntry("error", "auth_refused");
        assertThat(probe(run(DataConnection.KAFKA, "nobroker", tmp, 10))).containsEntry("error", "unreachable");
        // Banc K4 du 2026-11-25 : un principal de broker inconnu du KDC n'est dit qu'en INFO par le Selector (conf de journal
        // de la sonde), l'outil, lui, n'écrit que son délai sur la sortie standard.
        assertThat(probe(run(DataConnection.KAFKA, "service", tmp, 10))).containsEntry("error", "service_principal_unknown");
        assertThat(Files.readString(tmp.resolve("kafka-log4j"))).contains("-Dlog4j2.configurationFile=");
        assertThat(Files.readString(tmp.resolve("graal-probe/log4j2.properties")))
                .contains("logger.selector.name = org.apache.kafka.common.network.Selector", "logger.selector.level = DEBUG");
    }

    @Test
    @DisplayName("rendu : ni secret, ni debug, ni code du job ; hôte et chemin en mots inertes")
    void rendering() {
        String hdfs = render(DataConnection.HDFS, Map.of(), 40);
        assertThat(hdfs).startsWith("#!/bin/bash").doesNotContain("GRAAL_PROBE_SECRET").doesNotContain("GRAAL_KRB5_KEYTAB")
                .doesNotContain("unseal.properties").doesNotContain("DEBUG")
                .contains("graal_probe_host='nn.equipe-data.svc.cluster.local'");
    }
}
