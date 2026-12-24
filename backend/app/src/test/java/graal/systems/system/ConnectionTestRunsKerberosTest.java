package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0114, lot K4 (2026-11-25): the test of a KERBERIZED connection through a run — what the domain and the
 * scheduler share ({@link ConnectionTestRuns#kerberos}, {@link ConnectionTestRuns#kerberosModel}, the cleaned-up
 * line, the result with a FIXED message, the {@code KERBEROS_*} reason of a refused ticket).
 */
class ConnectionTestRunsKerberosTest {

    static DataConnection kerberized(String type) {
        DataConnection c = new DataConnection();
        c.setId("conn-k");
        c.setProjectId("p-1");
        c.setType(type);
        c.setHost(" nn.team-data.svc.cluster.local ");
        c.setKerberosPrincipal("svc-graal@AD.K0.TEST");
        c.setKerberosKdcs(List.of("dc.client-ad.svc.cluster.local:88"));
        c.setSecretId("s-keytab");
        return c;
    }

    @Test
    @DisplayName("kerberos(): hdfs, hive-metastore, kafka with a principal OR kerberos_managed; nothing else")
    void whichConnectionsAreKerberized() {
        assertThat(ConnectionTestRuns.kerberos(kerberized(DataConnection.HDFS))).isTrue();
        assertThat(ConnectionTestRuns.kerberos(kerberized(DataConnection.HIVE_METASTORE))).isTrue();
        assertThat(ConnectionTestRuns.kerberos(kerberized(DataConnection.KAFKA))).isTrue();
        DataConnection managed = new DataConnection();
        managed.setType(DataConnection.HDFS);
        managed.setKerberosManaged(true);
        assertThat(ConnectionTestRuns.kerberos(managed)).isTrue();
        DataConnection simple = new DataConnection();
        simple.setType(DataConnection.HDFS);
        assertThat(ConnectionTestRuns.kerberos(simple)).isFalse();
        DataConnection http = kerberized(DataConnection.HTTP);
        assertThat(ConnectionTestRuns.kerberos(http)).isFalse();
        assertThat(ConnectionTestRuns.kerberos(null)).isFalse();
    }

    @Test
    @DisplayName("model: the action of the type, neither secret nor keytab; path, RPC port, Kafka service, Spark conf as pairs")
    void model() {
        DataConnection hdfs = kerberized(DataConnection.HDFS);
        hdfs.setPath("k0/data");
        hdfs.setRpcPort(8021);
        Map<String, Object> m = ConnectionTestRuns.kerberosModel(hdfs, Map.of());
        assertThat(m).containsEntry("kind", "kerberos").containsEntry("type", "hdfs")
                .containsEntry("host", "nn.team-data.svc.cluster.local").containsEntry("port", 9870)
                .containsEntry("rpcPort", 8021).containsEntry("path", "/k0/data")
                .containsEntry("seconds", ConnectionTestRuns.KERBEROS_GESTURE_SECONDS);
        assertThat(m.toString()).doesNotContain("s-keytab").doesNotContain("svc-graal");
        assertThat(ConnectionTestRuns.kerberosModel(kerberized(DataConnection.HDFS), Map.of()))
                .containsEntry("rpcPort", 8020).containsEntry("path", "/");

        DataConnection kafka = kerberized(DataConnection.KAFKA);
        kafka.setKerberosServicePrincipal("kafka-svc/broker.example@AD.K0.TEST");
        assertThat(ConnectionTestRuns.kerberosModel(kafka, Map.of())).containsEntry("serviceName", "kafka-svc").containsEntry("port", 9092);
        assertThat(ConnectionTestRuns.kerberosModel(kerberized(DataConnection.KAFKA), Map.of())).containsEntry("serviceName", "kafka");

        Map<String, String> conf = new LinkedHashMap<>();
        conf.put("spark.hadoop.hive.metastore.uris", "thrift://hms:9083");
        conf.put("spark.hadoop.hive.metastore.sasl.enabled", "true");
        assertThat(ConnectionTestRuns.kerberosModel(kerberized(DataConnection.HIVE_METASTORE), conf))
                .containsEntry("sparkConf", List.of("spark.hadoop.hive.metastore.uris", "thrift://hms:9083",
                        "spark.hadoop.hive.metastore.sasl.enabled", "true"))
                .containsEntry("port", 9083);
    }

    @Test
    @DisplayName("cleaned line: CLOSED list of failures, known type, bounded count; ok false as soon as a failure is named")
    void sanitize() {
        Map<String, Object> ok = ConnectionTestRuns.sanitize(Map.of("probe", "kerberos", "type", "hive-metastore", "ok", true,
                "count", 3, "latency_ms", 4200, "server", "intruder", "message", "free text"));
        assertThat(ok).containsOnlyKeys("probe", "type", "ok", "count", "latency_ms")
                .containsEntry("ok", true).containsEntry("count", 3L).containsEntry("latency_ms", 4200L);

        Map<String, Object> forged = new HashMap<>(Map.of("probe", "kerberos", "type", "../etc", "ok", true, "error", "auth_refused"));
        assertThat(ConnectionTestRuns.sanitize(forged)).containsEntry("ok", false).containsEntry("error", "auth_refused")
                .doesNotContainKey("type");
        assertThat(ConnectionTestRuns.sanitize(Map.of("probe", "kerberos", "ok", false, "error", "rm -rf /")))
                .containsEntry("error", "failed");
        assertThat(ConnectionTestRuns.sanitize(Map.of("probe", "kerberos", "ok", false)))
                .containsEntry("error", "failed");
        assertThat(ConnectionTestRuns.sanitize(Map.of("probe", "kerberos", "ok", true, "kerberos_reason", "KERBEROS_INVENTE")))
                .containsEntry("ok", true).doesNotContainKey("kerberos_reason");
        assertThat(ConnectionTestRuns.sanitize(Map.of("probe", "kerberos", "ok", true, "count", 99_000_000_000L)))
                .containsEntry("count", 10_000_000L);
    }

    @Test
    @DisplayName("FIXED messages: green per type, failure of the named service, refused ticket = K1's KERBEROS_* reason")
    void messages() {
        ConnectionTestResult hdfs = ConnectionTestRuns.resultOf(run(Map.of("probe", "kerberos", "type", "hdfs", "ok", true,
                "latency_ms", 1800))).orElseThrow();
        assertThat(hdfs.isOk()).isTrue();
        assertThat(hdfs.getServer()).isEqualTo("hdfs");
        assertThat(hdfs.getMessage()).isEqualTo("HDFS namenode reachable (Kerberos, tested from a run)");
        assertThat(hdfs.getLatencyMs()).isEqualTo(1800L);

        assertThat(ConnectionTestRuns.resultOf(run(Map.of("probe", "kerberos", "type", "hive-metastore", "ok", true, "count", 2)))
                .orElseThrow().getMessage()).isEqualTo("Hive metastore reachable, 2 database(s) (Kerberos, tested from a run)");
        assertThat(ConnectionTestRuns.resultOf(run(Map.of("probe", "kerberos", "type", "kafka", "ok", true, "count", 0)))
                .orElseThrow().getMessage()).isEqualTo("Kafka broker reachable, 0 topic(s) visible (Kerberos, tested from a run)");

        ConnectionTestResult principal = ConnectionTestRuns.resultOf(run(Map.of("probe", "kerberos", "type", "kafka", "ok", false,
                "error", "service_principal_unknown"))).orElseThrow();
        assertThat(principal.isOk()).isFalse();
        assertThat(principal.getMessage()).startsWith("the KDC does not know the service principal of Kafka broker");

        for (String error : ConnectionTestRuns.KERBEROS_ERRORS) {
            ConnectionTestResult r = ConnectionTestRuns.resultOf(run(Map.of("probe", "kerberos", "type", "hdfs", "ok", false,
                    "error", error))).orElseThrow();
            assertThat(r.isOk()).as(error).isFalse();
            assertThat(r.getMessage()).as(error).endsWith("(Kerberos, tested from a run)");
        }

        ConnectionTestResult ticket = ConnectionTestRuns.resultOf(run(Map.of("probe", "kerberos", "kerberos_reason",
                "KERBEROS_KDC_UNREACHABLE"))).orElseThrow();
        assertThat(ticket.isOk()).isFalse();
        assertThat(ticket.getMessage()).isEqualTo("Kerberos ticket not obtained (KERBEROS_KDC_UNREACHABLE): "
                + KerberosFailures.CODES.get("KERBEROS_KDC_UNREACHABLE") + " (tested from a run)");
        // The run can go to the infrastructure of a cluster-secret identity (K3): the text does not name graal-run.
        assertThat(ticket.getMessage()).doesNotContain("graal-run");
    }

    @Test
    @DisplayName("a test run WITHOUT a probe line whose failed event names a KERBEROS_* reason: that is the result")
    void aRefusedTicketBecomesTheResult() {
        JobRun run = testRun();
        ConnectionTestRuns.copyResult(Map.of(), run, "KERBEROS_KEY_MISMATCH");
        assertThat(ConnectionTestRuns.resultOf(run).orElseThrow().getMessage())
                .startsWith("Kerberos ticket not obtained (KERBEROS_KEY_MISMATCH)");

        JobRun unknown = testRun();
        ConnectionTestRuns.copyResult(null, unknown, "SOMETHING_ELSE");
        assertThat(ConnectionTestRuns.resultOf(unknown)).isEmpty();

        // A probe line always wins over the reason; an ordinary run receives nothing.
        JobRun probed = testRun();
        ConnectionTestRuns.copyResult(Map.of(ConnectionTestRuns.ARTIFACT, Map.of("probe", "kerberos", "type", "hdfs", "ok", true)),
                probed, "KERBEROS_KDC_UNREACHABLE");
        assertThat(ConnectionTestRuns.resultOf(probed).orElseThrow().isOk()).isTrue();
        JobRun ordinary = new JobRun();
        ordinary.setMetadata(new Metadata());
        ConnectionTestRuns.copyResult(Map.of(), ordinary, "KERBEROS_KDC_UNREACHABLE");
        assertThat(ordinary.getMetadata().any()).doesNotContainKey(ConnectionTestRuns.RUN_RESULT);
    }

    private static JobRun testRun() {
        JobRun run = new JobRun();
        run.setMetadata(new Metadata());
        run.getMetadata().set(ConnectionTestRuns.RUN_MARKER, "conn-k");
        return run;
    }

    private static JobRun run(Map<String, Object> probe) {
        JobRun run = testRun();
        ConnectionTestRuns.copyResult(Map.of(ConnectionTestRuns.ARTIFACT, probe), run);
        return run;
    }
}
