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
 * The startup script of the {@code opensearch} container (ADR 0120), EXECUTED by {@code /bin/sh} under open-file
 * limits set by the test, with a dummy {@code opensearch-docker-entrypoint.sh} that records its arguments and
 * the soft limit it receives.
 *
 * <p>Measured on 2026-11-14 on the workstream's workstation: hard nofile 20,000, OpenSearch in cluster mode refuses to
 * start (bootstrap check, ≥ 65,535) in the middle of the JVM logs. The script raises the soft limit to the hard one,
 * and exits with code 78 and a message naming the node setting if it remains too low.</p>
 */
@EnabledOnOs({OS.LINUX, OS.MAC})
class OpenSearchStartScriptTest {

    @TempDir
    Path dir;

    /** Launches the script under {@code ulimit -Hn hard; ulimit -Sn soft}; returns the finished process. */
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

    /** True if this process can give itself a hard limit of at least {@code n} (already there, or root). */
    private static boolean canHaveHardLimit(long n) throws IOException, InterruptedException {
        Process p = new ProcessBuilder("/bin/sh", "-c", "ulimit -Hn " + n).start();
        return p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
    }

    @Test
    void aLowSoftLimitIsRaisedToTheHardOneAndTheImageEntrypointRuns() throws Exception {
        assumeTrue(canHaveHardLimit(70000), "hard limit of 70,000 unreachable on this workstation (neither root nor already there)");
        Process process = start("ulimit -Hn 70000 && ulimit -Sn 1024");
        assertThat(process.exitValue()).as(new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8)).isZero();
        // The image's ENTRYPOINT and CMD, identical, with the soft limit raised.
        assertThat(Files.readString(this.dir.resolve("out")).strip()).isEqualTo("70000 opensearch");
    }

    @Test
    void aLowHardLimitStopsWithANamedCauseAndNeverStartsOpenSearch() throws Exception {
        // The soft one first: a hard limit set below the soft one is refused (EINVAL).
        Process process = start("ulimit -Sn 1024 && ulimit -Hn 4096");
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.exitValue()).isEqualTo(78);
        assertThat(output).contains("nofile=4096 (hard: 4096) < 65535").contains("LimitNOFILE");
        assertThat(this.dir.resolve("out")).doesNotExist();
    }

    @Test
    void aSufficientLimitStartsAtOnce() throws Exception {
        assumeTrue(canHaveHardLimit(OpenSearchEngine.MIN_NOFILE), "hard limit of 65,535 unreachable on this workstation");
        Process process = start("ulimit -Hn " + OpenSearchEngine.MIN_NOFILE + " && ulimit -Sn " + OpenSearchEngine.MIN_NOFILE);
        assertThat(process.exitValue()).isZero();
        assertThat(Files.readString(this.dir.resolve("out")).strip()).isEqualTo(OpenSearchEngine.MIN_NOFILE + " opensearch");
    }
}
