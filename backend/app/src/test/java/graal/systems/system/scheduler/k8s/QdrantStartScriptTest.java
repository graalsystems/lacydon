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
 * Le script de démarrage d'un pair Qdrant (ADR 0120), EXÉCUTÉ par {@code /bin/sh} avec un {@code entrypoint.sh} factice.
 *
 * <p>Mesuré le 2026-11-14 sur k3s par {@code dev/smoke/datastores-bout-en-bout.sh} (Qdrant 3 répliques, création par
 * l'API) : deux créations sur trois, les pairs 1 et 2 démarrent avant que le pair 0 écoute sur le port p2p et paniquent
 * (« Can't initialize consensus: Failed to initialize Consensus for new Raft state: Failed to create timeout channel:
 * transport error », code 101) ; le pod passe {@code CrashLoopBackOff} et le magasin est lu {@code failed} 10 à 11 s
 * après sa création, avant de se reformer seul au redémarrage suivant. Un pair autre que 0 attend désormais que le port
 * p2p du pair 0 accepte une connexion (borné par {@code GRAAL_SEED_WAIT}, 300 s), puis rejoint le cluster.</p>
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
        // Le pair 0 vu par le script : « ${GRAAL_SEED}.${GRAAL_PEERS_DOMAIN} » = 127.0.0.1.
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
        // Le pair 0 n'écoute pas encore : le pair 1 ne démarre PAS Qdrant (il paniquait ici).
        assertThat(follower.waitFor(5, TimeUnit.SECONDS)).as("le pair 1 attend le pair 0").isFalse();
        assertThat(this.dir.resolve("args")).doesNotExist();
        try (ServerSocket seed = new ServerSocket(port, 50, InetAddress.getLoopbackAddress())) {
            assertThat(follower.waitFor(20, TimeUnit.SECONDS)).as("le pair 1 démarre dès que le pair 0 écoute").isTrue();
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

        // Borne atteinte : Qdrant démarre quand même (et le redémarrage de Kubernetes prend le relais), jamais d'attente infinie.
        Process follower = start("ds-x-2", port, 4);
        assertThat(follower.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(Files.readString(this.dir.resolve("args"))).contains("--bootstrap https://127.0.0.1:" + port);
    }
}
