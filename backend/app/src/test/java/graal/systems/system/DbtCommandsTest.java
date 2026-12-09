package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DbtCommandsTest {

    @Test
    @DisplayName("une suite de commandes, quel que soit le séparateur ; vide = build")
    void parsesASequence() {
        assertThat(DbtCommands.parse("run test")).containsExactly("run", "test");
        assertThat(DbtCommands.parse(" seed, run;TEST+snapshot ")).containsExactly("seed", "run", "test", "snapshot");
        assertThat(DbtCommands.parse(null)).containsExactly("build");
        assertThat(DbtCommands.parse("   ")).containsExactly("build");
    }

    @Test
    @DisplayName("une commande hors liste (deps tire internet, docs serve ouvre un serveur, une injection) est refusée en la nommant")
    void refusesUnknownCommands() {
        assertThatThrownBy(() -> DbtCommands.parse("run deps")).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("deps");
        assertThatThrownBy(() -> DbtCommands.parse("run;$(id)")).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("$(id)");
        assertThatThrownBy(() -> DbtCommands.parse("docs serve")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("adaptateurs : postgres, trino et duckdb sont dans l'image, les autres répondent 501 feature_disabled")
    void adapters() {
        assertThatCode(() -> DbtCommands.checkAdapter("postgres")).doesNotThrowAnyException();
        assertThatCode(() -> DbtCommands.checkAdapter("Trino")).doesNotThrowAnyException();
        assertThatCode(() -> DbtCommands.checkAdapter("duckdb")).doesNotThrowAnyException();
        assertThatCode(() -> DbtCommands.checkAdapter(null)).doesNotThrowAnyException();
        assertThatThrownBy(() -> DbtCommands.checkAdapter("bigquery")).isInstanceOf(FeatureDisabledException.class)
                .hasMessageContaining("dbt-adapter/bigquery");
    }

    @Test
    @DisplayName("project_dir : chemin absolu de l'image, caractères sûrs, jamais de segment ..")
    void projectDir() {
        assertThat(DbtCommands.isProjectDir("/app/transform")).isTrue();
        assertThat(DbtCommands.isProjectDir(" /opt/dbt/projet_1.v2 ")).isTrue();
        for (String bad : new String[]{null, "", "transform", "/app/../etc", "/app/$(id)", "/app/a b", "/app/x\n/y", "/app/'q'"}) {
            assertThat(DbtCommands.isProjectDir(bad)).as(String.valueOf(bad)).isFalse();
        }
    }
}
