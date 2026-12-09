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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Sqoop incrémental (ADR 0105, lot H7) : les options de {@link SqoopCommand}, validées avant tout run. */
class SqoopCommandIncrementalTest {

    @Test
    @DisplayName("append et lastmodified passent ; sans --last-value, graal-api relit celle du dernier run")
    void accepted() {
        List<String> append = SqoopCommand.parse("import --table conso --hive-import --hive-table demo.conso"
                + " --incremental append --check-column id");
        assertThat(append).contains("--incremental", "append", "--check-column", "id");
        assertThat(SqoopCommand.needsLastValue(append)).isTrue();
        List<String> merge = SqoopCommand.parse("import --table conso --hive-import --hive-table demo.conso"
                + " --incremental=lastmodified --check-column maj --merge-key id --last-value '2026-10-01 00:00:00'");
        assertThat(SqoopCommand.needsLastValue(merge)).isFalse();
        assertThat(SqoopCommand.needsLastValue(SqoopCommand.parse("import --table conso --target-dir /tmp/x"))).isFalse();
    }

    @Test
    @DisplayName("refus nommés : mode inconnu, colonne absente ou hors forme, fusion en append, options orphelines, autre outil")
    void refused() {
        for (String command : new String[]{
                "import --table t --target-dir /x --incremental full --check-column id",
                "import --table t --target-dir /x --incremental append",
                "import --table t --target-dir /x --incremental append --check-column 'id; DROP TABLE t'",
                "import --table t --hive-import --hive-table a.t --incremental append --check-column id --merge-key id",
                "import --table t --target-dir /x --check-column id",
                "import --table t --target-dir /x --last-value 3",
                "export --table t --export-dir /x --incremental append --check-column id"}) {
            assertThatThrownBy(() -> SqoopCommand.parse(command)).as(command).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("command :");
        }
    }
}
