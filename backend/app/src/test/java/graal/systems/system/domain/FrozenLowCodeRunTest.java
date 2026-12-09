package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.system.JobRun;
import graal.systems.system.LowCodeCredentials;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Revue de contrôle du 2026-09-30, point 3 : un {@code PATCH /jobs/{job}/runs/{run}} ne réécrit ni la
 * définition figée ni son empreinte ({@code JobManager.keepFrozenLowCodeDefinition}, appelé par
 * {@code internalUpdateRun}). Sans lui, un auteur changeait le code qu'un run déjà lancé fait traduire.
 */
class FrozenLowCodeRunTest {

    @Test
    @DisplayName("un PATCH qui réécrit lowcode_definition ET son empreinte ne change rien au run stocké")
    void aPatchCannotRewriteTheFrozenDefinition() {
        JobRun stored = run(Map2.of(LowCodeCredentials.RUN_DEFINITION, "{\"id\":\"original\"}",
                LowCodeCredentials.RUN_DEFINITION_SHA256, LowCodeCredentials.sha256("{\"id\":\"original\"}"),
                LowCodeCredentials.RUN_MODE, "pandas", LowCodeCredentials.RUN_IDENTITY, "identite-du-job"));
        JobRun patched = run(Map2.of(LowCodeCredentials.RUN_DEFINITION, "{\"id\":\"pirate\"}",
                LowCodeCredentials.RUN_DEFINITION_SHA256, LowCodeCredentials.sha256("{\"id\":\"pirate\"}"),
                LowCodeCredentials.RUN_MODE, "pyspark", LowCodeCredentials.RUN_IDENTITY, "autre-identite"));
        patched.getMetadata().set("note", "libre");

        JobManager.keepFrozenLowCodeDefinition(stored, patched);

        assertThat(patched.getMetadata().any())
                .containsEntry(LowCodeCredentials.RUN_DEFINITION, "{\"id\":\"original\"}")
                .containsEntry(LowCodeCredentials.RUN_DEFINITION_SHA256, LowCodeCredentials.sha256("{\"id\":\"original\"}"))
                .containsEntry(LowCodeCredentials.RUN_MODE, "pandas")
                .containsEntry(LowCodeCredentials.RUN_IDENTITY, "identite-du-job")
                .containsEntry("note", "libre");
    }

    @Test
    @DisplayName("un PATCH ne peut pas AJOUTER une définition figée à un run qui n'en a pas")
    void aPatchCannotAddAFrozenDefinition() {
        JobRun stored = run(Map2.of());
        JobRun patched = run(Map2.of(LowCodeCredentials.RUN_DEFINITION, "{}",
                LowCodeCredentials.RUN_DEFINITION_SHA256, LowCodeCredentials.sha256("{}")));

        JobManager.keepFrozenLowCodeDefinition(stored, patched);

        assertThat(patched.getMetadata().any()).doesNotContainKeys(LowCodeCredentials.RUN_DEFINITION, LowCodeCredentials.RUN_DEFINITION_SHA256);
    }

    private static JobRun run(java.util.Map<String, String> metadata) {
        JobRun run = new JobRun();
        Metadata m = new Metadata();
        metadata.forEach(m::set);
        run.setMetadata(m);
        return run;
    }

    private static final class Map2 {
        static java.util.Map<String, String> of(String... kv) {
            java.util.Map<String, String> map = new java.util.LinkedHashMap<>();
            for (int i = 0; i < kv.length; i += 2) {
                map.put(kv[i], kv[i + 1]);
            }
            return map;
        }
    }
}
