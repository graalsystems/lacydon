package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.system.NotebookOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Les règles d'un job notebook (ADR 0042 §4), refusées en 400 {@code JOB_INVALID} à la création. */
class NotebookJobValidationTest {

    private static final String NB = "{\"cells\":[],\"metadata\":{},\"nbformat\":4,\"nbformat_minor\":5}";

    private static NotebookOptions options(String path, String source) {
        NotebookOptions o = new NotebookOptions();
        o.setNotebook(path);
        o.setSource(source);
        return o;
    }

    @Test
    @DisplayName("exactement un notebook : chemin relatif .ipynb OU source nbformat 4")
    void exactlyOneNotebook() {
        assertThatCode(() -> JobManager.checkNotebook(options("rapports/mensuel.ipynb", null))).doesNotThrowAnyException();
        assertThatCode(() -> JobManager.checkNotebook(options(null, NB))).doesNotThrowAnyException();
        for (NotebookOptions bad : new NotebookOptions[]{options(null, null), options("a.ipynb", NB), options("/etc/passwd.ipynb", null),
                options("../autre/a.ipynb", null), options("a.py", null), options(null, "{\"cells\":[]}"), options(null, "pas du json")}) {
            assertThatThrownBy(() -> JobManager.checkNotebook(bad)).isInstanceOf(InternalException.class).hasMessageContaining("JOB_INVALID");
        }
        assertThatThrownBy(() -> JobManager.checkNotebook(options(null, "{\"cells\":[],\"nbformat\":4,\"x\":\"" + "a".repeat(NotebookOptions.MAX_SOURCE_BYTES) + "\"}")))
                .hasMessageContaining("limited");
    }

    @Test
    @DisplayName("paramètres : des identifiants Python ; noyau, délai et expérience bornés")
    void parametersAndSettings() {
        NotebookOptions o = options("a.ipynb", null);
        o.setParameters(Map.of("seuil", 1, "date_debut", "2026-01-01"));
        assertThatCode(() -> JobManager.checkNotebook(o)).doesNotThrowAnyException();
        o.setParameters(Map.of("x; import os", 1));
        assertThatThrownBy(() -> JobManager.checkNotebook(o)).hasMessageContaining("identifiers");
        NotebookOptions kernel = options("a.ipynb", null);
        kernel.setKernel("python3 --evil");
        assertThatThrownBy(() -> JobManager.checkNotebook(kernel)).hasMessageContaining("kernel");
        NotebookOptions timeout = options("a.ipynb", null);
        timeout.setCellTimeoutSeconds(0);
        assertThatThrownBy(() -> JobManager.checkNotebook(timeout)).hasMessageContaining("cell_timeout_seconds");
    }
}
