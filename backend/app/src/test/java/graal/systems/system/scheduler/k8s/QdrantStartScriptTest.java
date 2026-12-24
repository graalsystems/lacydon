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
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The startup script of a Qdrant peer (ADR 0120), EXECUTED by {@code /bin/sh} with a dummy {@code entrypoint.sh}.
 *
 * <p>Measured on 2026-11-14 on k3s by {@code dev/smoke/datastores-bout-en-bout.sh} (Qdrant 3 replicas, created through
 * the API): two creations out of three, peers 1 and 2 start before peer 0 listens on the p2p port and panic
 * ("Can't initialize consensus: Failed to initialize Consensus for new Raft state: Failed to create timeout channel:
 * transport error", code 101); the pod goes {@code CrashLoopBackOff} and the store reads {@code failed} 10 to 11 s
 * after its creation, before re-forming on its own at the next restart. A peer other than 0 now waits for peer 0's p2p
 * port to accept a connection (bounded by {@code GRAAL_SEED_WAIT}, 300 s), then joins the cluster.</p>
 */
@EnabledOnOs({OS.LINUX, OS.MAC})
class QdrantStartScriptTest {

    @TempDir
    Path dir;

    private Process start(String hostname, int port, int waitSeconds) throws IOException {
        Path entrypoint = this.dir.resolve("entrypoint.sh");
        Files.writeString(entrypoint, "#!/bin/sh\necho \"$@\" > \"$GRAAL_TEST_OUT\"\n");
        Files.setPosixFilePermissions(entrypoint, PosixFilePermissions.fromString("rwxr-xr-x"));
        ProcessBuilder builder = new ProcessBuilder("/bin/sh", "-c", QdrantEngine.START_SCRIPT).directory(this.dir.toFile());
        builder.environment().put("HOSTNAME", hostname);
        // Peer 0 as seen by the script: "${GRAAL_SEED}.${GRAAL_PEERS_DOMAIN}" = 127.0.0.1.
        builder.environment().put("GRAAL_SEED", "127");
        builder.environment().put("GRAAL_PEERS_DOMAIN", "0.0.1");
        builder.environment().put("GRAAL_P2P_PORT", Integer.toString(port));
        builder.environment().put("GRAAL_PEER_SCHEME", "https");
        builder.environment().put("GRAAL_SEED_WAIT", Integer.toString(waitSeconds));
        builder.environment().put("GRAAL_TEST_OUT", this.dir.resolve("args").toString());
        return builder.redirectErrorStream(true).start();
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return s.getLocalPort();
        }
    }

    @Test
    void aFollowerWaitsForTheSeedPeerBeforeBootstrapping() throws Exception {
        int port = freePort();
        Process follower = start("ds-x-1", port, 60);
        // Peer 0 is not listening yet: peer 1 does NOT start Qdrant (it panicked here).
        assertThat(follower.waitFor(5, TimeUnit.SECONDS)).as("peer 1 waits for peer 0").isFalse();
        assertThat(this.dir.resolve("args")).doesNotExist();
        try (ServerSocket seed = new ServerSocket(port, 50, InetAddress.getLoopbackAddress())) {
            assertThat(follower.waitFor(20, TimeUnit.SECONDS)).as("peer 1 starts as soon as peer 0 is listening").isTrue();
        }
        assertThat(follower.exitValue()).isZero();
        assertThat(Files.readString(this.dir.resolve("args")).strip())
                .isEqualTo("--bootstrap https://127.0.0.1:" + port + " --uri https://ds-x-1.0.0.1:" + port);
    }

    @Test
    void theSeedPeerStartsAtOnceAndAFollowerGivesUpWaitingAfterTheBound() throws Exception {
        int port = freePort();
        Process seed = start("ds-x-0", port, 60);
        assertThat(seed.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat(Files.readString(this.dir.resolve("args")).strip()).isEqualTo("--uri https://ds-x-0.0.0.1:" + port);
        Files.delete(this.dir.resolve("args"));

        // Bound reached: Qdrant starts anyway (and the Kubernetes restart takes over), never an infinite wait.
        Process follower = start("ds-x-2", port, 4);
        assertThat(follower.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(Files.readString(this.dir.resolve("args"))).contains("--bootstrap https://127.0.0.1:" + port);
    }
}
