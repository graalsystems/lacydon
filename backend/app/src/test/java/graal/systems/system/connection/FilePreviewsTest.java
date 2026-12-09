package graal.systems.system.connection;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.system.ConnectionInspection;
import org.apache.parquet.example.data.Group;
import org.apache.parquet.example.data.simple.SimpleGroupFactory;
import org.apache.parquet.hadoop.ParquetWriter;
import org.apache.parquet.hadoop.example.ExampleParquetWriter;
import org.apache.parquet.io.LocalOutputFile;
import org.apache.parquet.schema.MessageType;
import org.apache.parquet.schema.MessageTypeParser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** F1.8 (lot L07) : le schéma inféré et l'aperçu d'un fichier, par format. */
class FilePreviewsTest {

    @Test
    @DisplayName("CSV : séparateur deviné, types inférés, limite respectée et dite")
    void csv() {
        byte[] csv = "id;nom;prix;actif;jour\n1;stylo;1.5;true;2026-10-01\n2;cahier;3,2;false;2026-10-02\n3;gomme;0.8;true;2026-10-03\n"
                .getBytes(StandardCharsets.UTF_8);
        ConnectionInspection i = FilePreviews.preview("ventes.csv", csv, 2);
        assertThat(i.getFormat()).isEqualTo("csv");
        assertThat(i.getColumns()).extracting(ConnectionInspection.Column::getName).containsExactly("id", "nom", "prix", "actif", "jour");
        assertThat(i.getColumns()).extracting(ConnectionInspection.Column::getType).containsExactly("integer", "string", "double", "boolean", "date");
        assertThat(i.getRows()).hasSize(2);
        assertThat(i.isTruncated()).isTrue();
    }

    @Test
    @DisplayName("JSON : tableau ou une ligne par objet ; types unis (entier + décimal = décimal)")
    void json() {
        ConnectionInspection lines = FilePreviews.preview("x.jsonl", "{\"a\":1,\"b\":\"x\"}\n{\"a\":2.5,\"c\":true}\n".getBytes(StandardCharsets.UTF_8), 10);
        assertThat(lines.getColumns()).extracting(ConnectionInspection.Column::getName).containsExactly("a", "b", "c");
        assertThat(lines.getColumns().get(0).getType()).isEqualTo("double");
        assertThat(lines.getRows().get(1)).containsExactly("2.5", null, "true");
        ConnectionInspection array = FilePreviews.preview("x.json", "[{\"a\":1},{\"a\":2},{\"a\":3}]".getBytes(StandardCharsets.UTF_8), 2);
        assertThat(array.getRows()).hasSize(2);
        assertThat(array.isTruncated()).isTrue();
    }

    @Test
    @DisplayName("Parquet : schéma du pied de fichier et premières lignes, sans système de fichiers Hadoop")
    void parquet(@TempDir Path dir) throws Exception {
        MessageType schema = MessageTypeParser.parseMessageType(
                "message ventes { required int64 id; optional binary nom (STRING); optional double prix; }");
        Path file = dir.resolve("ventes.parquet");
        SimpleGroupFactory groups = new SimpleGroupFactory(schema);
        try (ParquetWriter<Group> writer = ExampleParquetWriter.builder(new LocalOutputFile(file)).withType(schema).build()) {
            for (int n = 1; n <= 5; n++) {
                writer.write(groups.newGroup().append("id", (long) n).append("nom", "article-" + n).append("prix", n * 1.5));
            }
        }
        ConnectionInspection i = FilePreviews.preview("ventes.parquet", Files.readAllBytes(file), 3);
        assertThat(i.getColumns()).extracting(ConnectionInspection.Column::getName).containsExactly("id", "nom", "prix");
        assertThat(i.getColumns()).extracting(ConnectionInspection.Column::getType).containsExactly("integer", "string", "double");
        assertThat(i.getColumns().get(0).getNullable()).isFalse();
        assertThat(i.getRows()).hasSize(3);
        assertThat(i.getRows().get(0)).containsExactly("1", "article-1", "1.5");
        assertThat(i.isTruncated()).isTrue();
    }

    @Test
    @DisplayName("SAS : un vrai .sas7bdat (jeu « airline » de pandas, BSD-3) lu par parso")
    void sas() throws Exception {
        byte[] content = getClass().getResourceAsStream("/connections/airline.sas7bdat").readAllBytes();
        ConnectionInspection i = FilePreviews.preview("airline.sas7bdat", content, 5);
        assertThat(i.getFormat()).isEqualTo("sas7bdat");
        assertThat(i.getColumns()).extracting(ConnectionInspection.Column::getName).containsExactly("YEAR", "Y", "W", "R", "L", "K");
        assertThat(i.getRows()).hasSize(5);
        assertThat(((Number) i.getRows().get(0).get(0)).doubleValue()).isBetween(1948.0, 1948.1);
        assertThat(i.isTruncated()).isTrue();
    }

    @Test
    @DisplayName("format inconnu ou fichier illisible : 400 nommé, jamais une trace")
    void refusals() {
        assertThatThrownBy(() -> FilePreviews.preview("x.exe", new byte[]{1}, 5))
                .isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("CONNECTION_INVALID"));
        assertThatThrownBy(() -> FilePreviews.preview("x.parquet", "pas du parquet".getBytes(StandardCharsets.UTF_8), 5))
                .isInstanceOf(InternalException.class);
        assertThatThrownBy(() -> FilePreviews.preview("x.sas7bdat", new byte[100], 5)).isInstanceOf(InternalException.class);
    }
}
