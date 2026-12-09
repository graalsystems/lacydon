package graal.systems.system;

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

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Le type {@code compare} (ADR 0105, lot H8) : validation à l'écriture et plan du script. */
class CompareTest {

    private static Job job(CompareOptions options) {
        Job job = new Job();
        job.setOptions(options);
        return job;
    }

    private static CompareOptions options(String left, String right) {
        CompareOptions o = new CompareOptions();
        o.setLeft(left);
        o.setRight(right);
        return o;
    }

    @Test
    @DisplayName("hive contre graal : la connexion du métastore est citée ; le plan porte les deux côtés analysés")
    void hiveAgainstGraal() {
        CompareOptions o = options("hive:ventes.commandes", " graal:lac.commandes ");
        o.setMetastoreConnectionId("conn-hms");
        o.setKeys(List.of("id", "id"));
        Compare.normalize(job(o));
        assertThat(o.getConnections()).containsExactly("conn-hms");
        Map<String, Object> plan = Compare.plan(o);
        assertThat(plan.get("left")).isEqualTo(Map.of("kind", "hive", "database", "ventes", "table", "commandes"));
        assertThat(plan.get("right")).isEqualTo(Map.of("kind", "graal", "database", "lac", "table", "commandes"));
        assertThat(plan).containsEntry("keys", List.of("id")).containsEntry("tolerance", 0.0).containsEntry("sample_rows", 20)
                .containsEntry("fail_on_difference", false);
    }

    @Test
    @DisplayName("table Hive sur le HDFS du client : la connexion hdfs est citée après le métastore ; refusée sans côté hive")
    void hiveOnHdfs() {
        CompareOptions o = options("hive:ventes.commandes", "graal:lac.commandes");
        o.setMetastoreConnectionId("conn-hms");
        o.setHdfsConnectionId(" conn-nn ");
        Compare.normalize(job(o));
        assertThat(o.getConnections()).containsExactly("conn-hms", "conn-nn");
        CompareOptions s3 = options("parquet:s3a://lac-projet/x", "graal:lac.commandes");
        s3.setHdfsConnectionId("conn-nn");
        assertThatThrownBy(() -> Compare.normalize(job(s3))).hasMessageContaining("hdfs_connection_id: only with a hive: side");
        CompareOptions bad = options("hive:ventes.commandes", "graal:lac.commandes");
        bad.setMetastoreConnectionId("conn-hms");
        bad.setHdfsConnectionId("conn nn");
        assertThatThrownBy(() -> Compare.normalize(job(bad))).hasMessageContaining("hdfs_connection_id: [A-Za-z0-9-]");
    }

    @Test
    @DisplayName("parquet en s3a contre graal : sans métastore, bucket du run reconnu")
    void s3AgainstGraal() {
        CompareOptions o = options("parquet:s3a://lac-projet/export/commandes", "graal:lac.commandes");
        o.setConnections(List.of("restes"));
        Compare.normalize(job(o));
        assertThat(o.getConnections()).isNull();
        assertThat(Compare.bucket(o.getLeft())).isEqualTo("lac-projet");
        assertThat(Compare.bucket(o.getRight())).isNull();
    }

    @Test
    @DisplayName("refus nommés : côté hors forme, chemin remontant, deux buckets, métastore manquant ou superflu, colonnes, tolérance")
    void refused() {
        for (CompareOptions o : new CompareOptions[]{
                options("hive:ventes.`x`", "graal:lac.t"),
                options("jdbc:postgresql://h/d", "graal:lac.t"),
                options("parquet:s3a://lac/../autre", "graal:lac.t"),
                options("parquet:s3a://lac-a/x", "orc:s3a://lac-b/y"),
                options("hive:ventes.t", "graal:lac.t"),
                withMetastore(options("graal:lac.t", "graal:lac.u")),
                withKeys(options("graal:lac.t", "graal:lac.u"), List.of("id) OR (1")),
                withTolerance(options("graal:lac.t", "graal:lac.u"), 2.0)}) {
            assertThatThrownBy(() -> Compare.normalize(job(o))).as(o.getLeft() + " / " + o.getRight())
                    .isInstanceOf(graal.systems.core.InternalException.class);
        }
    }

    private static CompareOptions withMetastore(CompareOptions o) {
        o.setMetastoreConnectionId("conn-hms");
        return o;
    }

    private static CompareOptions withKeys(CompareOptions o, List<String> keys) {
        o.setKeys(keys);
        return o;
    }

    private static CompareOptions withTolerance(CompareOptions o, double tolerance) {
        o.setTolerance(tolerance);
        return o;
    }
}
