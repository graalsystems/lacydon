package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Le script de démarrage du conteneur {@code opensearch} (ADR 0120), EXÉCUTÉ par {@code /bin/sh} sous des limites de
 * fichiers ouverts posées par le test, avec un {@code opensearch-docker-entrypoint.sh} factice qui note ses arguments et
 * la limite souple qu'il reçoit.
 *
 * <p>Mesuré le 2026-11-14 sur le poste du chantier : nofile dur 20 000, OpenSearch en cluster refuse de démarrer
 * (bootstrap check, ≥ 65 535) au milieu des journaux de la JVM. Le script remonte la limite souple à la dure, et sort en
 * code 78 avec un message qui nomme le réglage de nœud si elle reste trop basse.</p>
 */
@EnabledOnOs({OS.LINUX, OS.MAC})
class OpenSearchStartScriptTest {

    @TempDir
    Path dir;

    /** Lance le script sous {@code ulimit -Hn hard; ulimit -Sn soft} ; rend le processus fini. */
    private Process start(String limits) throws Exception {
        Path entrypoint = this.dir.resolve("opensearch-docker-entrypoint.sh");
        Files.writeString(entrypoint, "#!/bin/sh\necho \"$(ulimit -n) $*\" > \"$GRAAL_TEST_OUT\"\n");
        Files.setPosixFilePermissions(entrypoint, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path script = this.dir.resolve("start.sh");
        Files.writeString(script, OpenSearchEngine.START_SCRIPT);
        ProcessBuilder builder = new ProcessBuilder("/bin/sh", "-c", limits + " && exec /bin/sh \"$0\"", script.toString())
                .directory(this.dir.toFile());
        builder.environment().put("GRAAL_TEST_OUT", this.dir.resolve("out").toString());
        Process process = builder.redirectErrorStream(true).start();
        assertThat(process.waitFor(20, TimeUnit.SECONDS)).isTrue();
        return process;
    }

    /** Vrai si ce processus peut se donner une limite dure d'au moins {@code n} (déjà là, ou root). */
    private static boolean canHaveHardLimit(long n) throws IOException, InterruptedException {
        Process p = new ProcessBuilder("/bin/sh", "-c", "ulimit -Hn " + n).start();
        return p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
    }

    @Test
    void aLowSoftLimitIsRaisedToTheHardOneAndTheImageEntrypointRuns() throws Exception {
        assumeTrue(canHaveHardLimit(70000), "limite dure de 70 000 inatteignable sur ce poste (ni root ni déjà là)");
        Process process = start("ulimit -Hn 70000 && ulimit -Sn 1024");
        assertThat(process.exitValue()).as(new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8)).isZero();
        // L'ENTRYPOINT et la CMD de l'image, à l'identique, avec la limite souple remontée.
        assertThat(Files.readString(this.dir.resolve("out")).strip()).isEqualTo("70000 opensearch");
    }

    @Test
    void aLowHardLimitStopsWithANamedCauseAndNeverStartsOpenSearch() throws Exception {
        // La souple d'abord : une limite dure posée sous la souple est refusée (EINVAL).
        Process process = start("ulimit -Sn 1024 && ulimit -Hn 4096");
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.exitValue()).isEqualTo(78);
        assertThat(output).contains("nofile=4096 (dur: 4096) < 65535").contains("LimitNOFILE");
        assertThat(this.dir.resolve("out")).doesNotExist();
    }

    @Test
    void aSufficientLimitStartsAtOnce() throws Exception {
        assumeTrue(canHaveHardLimit(OpenSearchEngine.MIN_NOFILE), "limite dure de 65 535 inatteignable sur ce poste");
        Process process = start("ulimit -Hn " + OpenSearchEngine.MIN_NOFILE + " && ulimit -Sn " + OpenSearchEngine.MIN_NOFILE);
        assertThat(process.exitValue()).isZero();
        assertThat(Files.readString(this.dir.resolve("out")).strip()).isEqualTo(OpenSearchEngine.MIN_NOFILE + " opensearch");
    }
}
