package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.net.DestinationPolicy;
import graal.systems.system.OracleOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static graal.systems.system.sql.FakeOracleListener.packet;
import static graal.systems.system.sql.FakeOracleListener.redirect;
import static graal.systems.system.sql.FakeOracleListener.redirection;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What a HOSTILE Oracle listener can ask of the driver (ADR 0141). It answers the first packet with a whole connect
 * descriptor, or with anything else. The only thing it obtains is that graal-api dials ANOTHER address the destination
 * rule allows, in the same protocol, with its own words. {@code OracleTlsContainerTest} plays the redirect of a real
 * listener.
 */
class OracleRedirectTest {

    private static final InetAddress HERE = FakeOracleListener.address();
    private static final String HOST = HERE.getHostAddress();
    private static final Duration SHORT = Duration.ofSeconds(3);
    private static final FakeOracleListener.Answer SILENCE = client -> { };
    /** REFUSE (type 4): reasons, then an empty text. The driver does not insist. */
    private static final FakeOracleListener.Answer REFUSAL = client -> client.getOutputStream().write(packet(4, new byte[4]));

    /** Accepts, then answers in the driver's own protocol (type 6): version 6, and lists it reads further than they go. */
    private static final FakeOracleListener.Answer SHORT_PROTOCOL = client -> {
        client.getOutputStream().write(FakeOracleListener.acceptance());
        client.getInputStream().read(new byte[8192]);
        client.getOutputStream().write(packet(6, new byte[]{0, 0, 1, 6, 0, 'x', 0, 1, 0, 0, 0, 0, 0, 1, 9}));
    };

    @Test
    @DisplayName("sent to an address the rule allows: dialed once, with our words and none of the listener's")
    void followed() throws Exception {
        for (String mode : new String[]{null, "require"}) {
            String address = "(ADDRESS=(PROTOCOL=" + protocol(mode) + ")(HOST=" + HOST + ")(PORT=%d))";
            for (String descriptor : List.of(address, "(DESCRIPTION=" + address + ")",
                    "(DESCRIPTION=(RETRY_COUNT=1000000)(RETRY_DELAY=0)(SDU=65535)(SECURITY=(SSL_SERVER_DN_MATCH=no))"
                            + address + "(CONNECT_DATA=(SERVICE_NAME=other)(CID=(PROGRAM=other))))")) {
                if (mode != null && descriptor.contains("SECURITY")) {
                    continue; // The driver refuses that word over TLS.
                }
                try (FakeOracleListener next = listener(mode, REFUSAL);
                     FakeOracleListener listener = listener(mode, redirect(descriptor.formatted(next.port())))) {
                    assertUnavailable(listener, mode);
                    assertThat(next.clients()).as("ssl_mode=" + mode + " " + descriptor).isEqualTo(1);
                    assertThat(next.firstPacket()).as(descriptor).contains("(SERVICE_NAME=svc)", "(PORT=" + next.port() + ")")
                            .doesNotContain("other", "RETRY", "SECURITY");
                    assertThat(listener.clients()).isEqualTo(1);
                }
            }
        }
    }

    @Test
    @Timeout(120)
    @DisplayName("sent to an internal address, directly or through a proxy: never dialed, in clear nor over tcps")
    void nothingInternal() throws Exception {
        for (String mode : new String[]{null, "require"}) {
            String protocol = protocol(mode);
            String elsewhere = "(PROTOCOL=" + protocol + ")(HOST=" + HOST + ")(PORT=1)";
            for (String descriptor : List.of(
                    "(DESCRIPTION=(ADDRESS=(PROTOCOL=" + protocol + ")(HOST=127.0.0.1)(PORT=%d)))",
                    "(ADDRESS=(PROTOCOL=" + protocol + ")(HOST=127.0.0.1)(PORT=%d))",
                    "(ADDRESS=(PROTOCOL=" + protocol + ")(HOST=localhost)(PORT=%d))",
                    "(DESCRIPTION=(ADDRESS=" + elsewhere + ")(ADDRESS=(PROTOCOL=" + protocol + ")(HOST=127.0.0.1)(PORT=%d)))",
                    "(DESCRIPTION=(ADDRESS=(HTTPS_PROXY=127.0.0.1)(HTTPS_PROXY_PORT=%d)" + elsewhere + "))",
                    "(DESCRIPTION=(HTTPS_PROXY=127.0.0.1)(HTTPS_PROXY_PORT=%d)(ADDRESS=" + elsewhere + "))",
                    "(DESCRIPTION=(ADDRESS=" + elsewhere + ")(ADDRESS=(HTTPS_PROXY=127.0.0.1)(HTTPS_PROXY_PORT=%d)" + elsewhere + "))",
                    "(DESCRIPTION=(ADDRESS=(PROTOCOL=sdp)(HOST=127.0.0.1)(PORT=%d)))",
                    "(DESCRIPTION=(ADDRESS=(PROTOCOL=wss)(HOST=127.0.0.1)(PORT=%d)(WEBSOCK_URI=/)))")) {
                try (FakeOracleListener internal = FakeOracleListener.count(InetAddress.getByName("127.0.0.1"));
                     FakeOracleListener listener = listener(mode, redirect(descriptor.formatted(internal.port())))) {
                    assertUnavailable(listener, mode);
                    assertThat(listener.clients()).as(descriptor).isEqualTo(1);
                    assertThat(internal.clients()).as("ssl_mode=" + mode + " " + descriptor).isZero();
                }
            }
        }
    }

    @Test
    @DisplayName("the protocol does not change: neither from tcps to a clear address, nor the other way")
    void sameProtocol() throws Exception {
        for (String mode : new String[]{null, "require"}) {
            try (FakeOracleListener next = FakeOracleListener.count(HERE);
                 FakeOracleListener listener = listener(mode, redirect("(DESCRIPTION=(ADDRESS=(PROTOCOL="
                         + protocol(mode == null ? "require" : null) + ")(HOST=" + HOST + ")(PORT=" + next.port() + ")))"))) {
                assertUnavailable(listener, mode);
                assertThat(next.clients()).as("ssl_mode=" + mode).isZero();
            }
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    @DisplayName("sent to a local server process: no program of this machine is started")
    void noProgram(@TempDir Path dir) throws Exception {
        Path started = dir.resolve("started");
        Path program = Files.createDirectories(dir.resolve("bin")).resolve("oracle");
        Files.writeString(program, "#!/bin/sh\n: > '" + started + "'\n");
        Files.setPosixFilePermissions(program, PosixFilePermissions.fromString("rwxr-xr-x"));
        for (String mode : new String[]{null, "require"}) {
            for (String descriptor : List.of(
                    "(DESCRIPTION=(LOCAL=YES)(ENVS='ORACLE_HOME=" + dir + ",ORACLE_SID=x')(ADDRESS=(PROTOCOL=beq)(HOST=" + HOST + ")))",
                    "(DESCRIPTION=(ENVS=(ORACLE_HOME=" + dir + ")(ORACLE_SID=x))(ADDRESS=(PROTOCOL=beq)(HOST=" + HOST + ")))")) {
                try (FakeOracleListener listener = listener(mode, redirect(descriptor))) {
                    assertUnavailable(listener, mode);
                    Thread.sleep(500);
                    assertThat(started).as(descriptor).doesNotExist();
                }
            }
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    @DisplayName("sent to a tcps address with a wallet of this machine: nobody opens it")
    void noWallet(@TempDir Path dir) throws Exception {
        // A pipe: opening it to write only returns once somebody opens it to read.
        Path wallet = dir.resolve("cwallet.sso");
        assertThat(new ProcessBuilder("mkfifo", wallet.toString()).start().waitFor()).isZero();
        Thread reader = Thread.ofPlatform().daemon().start(() -> {
            try {
                Files.newOutputStream(wallet).close();
            } catch (Exception e) {
                // The directory is gone: nobody read it.
            }
        });
        try (FakeOracleListener listener = listener(null, redirect("(DESCRIPTION=(ADDRESS=(PROTOCOL=tcps)(HOST=" + HOST
                + ")(PORT=1))(SECURITY=(MY_WALLET_DIRECTORY=" + dir + ")))"))) {
            assertUnavailable(listener, null);
            assertThat(reader.join(Duration.ofMillis(500))).as("the wallet was opened").isFalse();
        }
    }

    @Test
    @Timeout(60)
    @DisplayName("a million retries, at once or in a day: one call to the new address, and it is over")
    void retries() throws Exception {
        for (String delay : new String[]{"0", "1", "86400"}) {
            try (FakeOracleListener next = FakeOracleListener.count(HERE);
                 FakeOracleListener listener = listener(null, redirect("(DESCRIPTION=(RETRY_COUNT=1000000)(RETRY_DELAY=" + delay
                         + ")(ADDRESS=(PROTOCOL=tcp)(HOST=" + HOST + ")(PORT=" + next.port() + ")))"))) {
                long start = System.nanoTime();
                assertUnavailable(listener, null);
                assertThat(Duration.ofNanos(System.nanoTime() - start)).as(delay).isLessThan(Duration.ofSeconds(8));
                Thread.sleep(1200);
                assertThat(next.clients()).as(delay).isEqualTo(1);
            }
        }
    }

    @Test
    @Timeout(60)
    @DisplayName("redirected to itself for ever: followed three times")
    void loop() throws Exception {
        for (String mode : new String[]{null, "require"}) {
            FakeOracleListener[] self = new FakeOracleListener[1];
            try (FakeOracleListener listener = listener(mode, client -> client.getOutputStream().write(redirection(
                    "(ADDRESS=(PROTOCOL=" + protocol(mode) + ")(HOST=" + HOST + ")(PORT=" + self[0].port() + "))")))) {
                self[0] = listener;
                assertUnavailable(listener, mode);
                assertThat(listener.clients()).as("ssl_mode=" + mode).isEqualTo(1 + OracleTransport.REDIRECTS);
            }
        }
    }

    @Test
    @DisplayName("an answer that is no address: refused, whatever the driver makes of it")
    void nonsense() throws Exception {
        for (String descriptor : List.of("", "((((((((", "(DESCRIPTION=(CONNECT_DATA=(SERVICE_NAME=svc)))",
                "(ADDRESS=(PROTOCOL=tcp)(HOST=" + HOST + ")(PORT=99999))", "(ADDRESS=(PROTOCOL=tcp)(HOST=" + HOST + ")(PORT=0))",
                "(ADDRESS=(PROTOCOL=tcp)(HOST=" + HOST + "/x?a=b)(PORT=1521))", "(ADDRESS=(PROTOCOL=tcp)(PORT=1521))")) {
            try (FakeOracleListener listener = listener(null, redirect(descriptor))) {
                assertUnavailable(listener, null);
            }
        }
    }

    @Test
    @Timeout(60)
    @DisplayName("a name with several addresses, declared or in a redirect: one after the other, once each, until one answers")
    void everyAddress() throws Exception {
        // Allowed below, and nobody can be there: the connection fails at once.
        InetAddress dead = InetAddress.getByName("255.255.255.255");
        try (FakeOracleListener last = listener(null, REFUSAL);
             FakeOracleListener first = listener(null, redirect("(ADDRESS=(PROTOCOL=tcp)(HOST=node.example)(PORT=" + last.port() + "))"))) {
            ExternalJdbc.Resolver names = host -> host.equals("node.example") ? new InetAddress[]{HERE, dead, HERE}
                    : new InetAddress[]{dead, HERE, dead};
            OracleOptions options = options(first, null);
            options.setHost("db.example");
            DestinationPolicy policy = DestinationPolicy.of(HOST + "/32,255.255.255.255/32");
            assertUnavailable(options, names, policy);
            assertThat(first.clients()).as("the one that answers is the last one called").isEqualTo(1);
            assertThat(last.clients()).as("once each").isEqualTo(1);
            assertThatThrownBy(() -> OracleTransport.open(OracleOptions.jdbcUrl("node.example:" + last.port(), "svc", null),
                    ExternalJdbc.properties(options, "u", "p"), names, policy, false))
                    .as("a refusal of the listener: the next address").hasMessageStartingWith("unreachable");
        }
    }

    @Test
    @Timeout(60)
    @DisplayName("a name with a great many addresses: the first eight and no more")
    void notEveryAddressOfAHugeName() throws Exception {
        for (int before : new int[]{OracleTransport.ADDRESSES - 1, OracleTransport.ADDRESSES}) {
            // Multicast: a TCP connection to these fails at once, without a packet.
            InetAddress[] many = new InetAddress[4000];
            for (int i = 0; i < many.length; i++) {
                many[i] = InetAddress.getByAddress(new byte[]{(byte) 224, 0, (byte) (i >> 8), (byte) i});
            }
            many[before] = HERE;
            try (FakeOracleListener listener = listener(null, REFUSAL)) {
                OracleOptions options = options(listener, null);
                options.setHost("db.example");
                assertUnavailable(options, host -> many, DestinationPolicy.of(HOST + "/32,224.0.0.0/8"));
                assertThat(listener.clients()).as(before + " others before").isEqualTo(before < OracleTransport.ADDRESSES ? 1 : 0);
            }
        }
    }

    @Test
    @Timeout(60)
    @DisplayName("one refused address among those of a redirect's name: none is dialed")
    void everyAddressIsChecked() throws Exception {
        try (FakeOracleListener next = FakeOracleListener.count(HERE);
             FakeOracleListener listener = listener(null, redirect("(ADDRESS=(PROTOCOL=tcp)(HOST=node.example)(PORT=" + next.port() + "))"))) {
            InetAddress loopback = InetAddress.getByName("127.0.0.1");
            assertUnavailable(options(listener, null), host -> host.equals("node.example") ? new InetAddress[]{HERE, loopback}
                    : InetAddress.getAllByName(host), policy());
            assertThat(next.clients()).isZero();
        }
    }

    @Test
    @Timeout(90)
    @DisplayName("silence, an answer byte by byte, the same request for ever: over at the time limit, socket closed")
    void timeLimit() throws Exception {
        byte[] slow = redirection("(".repeat(20_000));
        List<FakeOracleListener.Answer> answers = List.of(
                SILENCE,
                client -> {
                    for (byte b : slow) {
                        client.getOutputStream().write(b);
                        Thread.sleep(200);
                    }
                },
                client -> {
                    // RESEND (type 11): the driver sends its first packet again.
                    do {
                        client.getOutputStream().write(packet(11, new byte[0]));
                    } while (client.getInputStream().read(new byte[8192]) >= 0);
                });
        for (int i = 0; i < answers.size(); i++) {
            // Once called, once sent there by a first listener: the limit is for the whole.
            try (FakeOracleListener last = listener(null, answers.get(i));
                 FakeOracleListener first = listener(null, redirect("(ADDRESS=(PROTOCOL=tcp)(HOST=" + HOST + ")(PORT=" + last.port() + "))"))) {
                for (FakeOracleListener called : List.of(last, first)) {
                    assertThat(timeToFail(called)).as("answer " + i).isLessThan(SHORT.plusSeconds(4));
                    assertThat(soon(() -> last.open() == 0)).as("answer " + i + ", socket closed").isTrue();
                }
                assertThat(last.clients()).isEqualTo(2);
            }
        }
    }

    @Test
    @Timeout(60)
    @DisplayName("redirects that each take their time: the limit is for all of them")
    void timeLimitOfTheWhole() throws Exception {
        FakeOracleListener[] self = new FakeOracleListener[1];
        try (FakeOracleListener listener = listener(null, client -> {
            Thread.sleep(SHORT.toMillis() * 2 / 3);
            client.getOutputStream().write(redirection("(ADDRESS=(PROTOCOL=tcp)(HOST=" + HOST + ")(PORT=" + self[0].port() + "))"));
        })) {
            self[0] = listener;
            assertThat(timeToFail(listener)).isLessThan(SHORT.plusSeconds(2));
        }
    }

    @Test
    @Timeout(120)
    @DisplayName("a failure the driver did not foresee: no socket stays open")
    void noSocketLeft(@TempDir Path dir) throws Exception {
        Map<String, FakeOracleListener.Answer> answers = Map.of(
                "send again, over a new TLS session", client -> {
                    client.getOutputStream().write(packet(11, 8, new byte[0]));
                    client.getInputStream().read(new byte[8192]);
                    client.getOutputStream().write(packet(11, 8, new byte[0]));
                },
                "accepted, in a packet too short", client -> client.getOutputStream().write(packet(2, new byte[]{1, 62, 0, 0, 32, 0, 0, 0, 0, 1})),
                "accepted, then a protocol answer too short", SHORT_PROTOCOL);
        for (Map.Entry<String, FakeOracleListener.Answer> answer : answers.entrySet()) {
            for (String mode : new String[]{null, "require"}) {
                try (FakeOracleListener listener = listener(mode, answer.getValue())) {
                    leavesNothingOpen(listener, mode, answer.getKey());
                }
            }
        }
        try (FakeOracleListener listener = listener("verify", REFUSAL)) {
            leavesNothingOpen(listener, "verify", "a certificate nobody signed");
            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(null, null);
            store.setCertificateEntry("server", listener.certificate());
            Path file = dir.resolve("trusted.p12");
            try (OutputStream out = Files.newOutputStream(file)) {
                store.store(out, "changeit".toCharArray());
            }
            OracleTlsContainerTest.trusting(file, () -> {
                leavesNothingOpen(listener, "verify", "the certificate of another name");
                return null;
            });
            assertThat(listener.firstPacket()).as("nothing was said to these").isEmpty();
        }
    }

    @Test
    @Timeout(60)
    @DisplayName("the same while others connect: the driver takes a socket off its selector as soon as it is done with it")
    void noSocketLeftInACrowd() throws Exception {
        // One object for all, as the resolver of the JVM gives for a name it remembers.
        ExternalJdbc.Resolver remembered = host -> new InetAddress[]{HERE};
        try (FakeOracleListener others = listener(null, REFUSAL); FakeOracleListener listener = listener(null, SHORT_PROTOCOL)) {
            AtomicBoolean over = new AtomicBoolean();
            List<Thread> crowd = Stream.generate(() -> Thread.ofPlatform().start(() -> {
                while (!over.get()) {
                    assertUnavailable(options(others, null), remembered, policy());
                }
            })).limit(4).toList();
            for (int i = 0; i < 100; i++) {
                assertUnavailable(options(listener, null), remembered, policy());
            }
            over.set(true);
            for (Thread one : crowd) {
                one.join();
            }
            assertThat(listener.clients()).isEqualTo(100);
            assertThat(soon(() -> listener.open() == 0)).as("%d sockets still open", listener.open()).isTrue();
        }
    }

    @Test
    @Timeout(60)
    @DisplayName("the caller gives up: the socket is closed, whatever the driver is waiting for")
    void interrupted() throws Exception {
        for (String mode : new String[]{null, "require"}) {
            try (FakeOracleListener listener = listener(mode, SILENCE)) {
                Thread caller = Thread.ofPlatform().start(() -> assertUnavailable(listener, mode));
                assertThat(soon(() -> !listener.firstPacket().isEmpty())).isTrue();
                caller.interrupt();
                assertThat(caller.join(Duration.ofSeconds(2))).isTrue();
                assertThat(soon(() -> listener.open() == 0)).as("ssl_mode=" + mode).isTrue();
            }
            // Gone before the driver has an answer of any kind.
            try (FakeOracleListener listener = listener(mode, SHORT_PROTOCOL)) {
                for (int i = 0; i < 50; i++) {
                    Thread.currentThread().interrupt();
                    assertUnavailable(listener, mode);
                    assertThat(Thread.interrupted()).isTrue();
                }
                listener.clients();
                assertThat(soon(() -> listener.open() == 0)).as("ssl_mode=%s, %d sockets still open", mode, listener.open()).isTrue();
            }
        }
    }

    /** Without the help of another connection, which would also move the driver's selector. */
    private static void leavesNothingOpen(FakeOracleListener listener, String mode, String what) throws InterruptedException {
        int before = listener.clients();
        for (int i = 0; i < 3; i++) {
            assertUnavailable(listener, mode);
        }
        assertThat(listener.clients()).as("ssl_mode=" + mode + ", " + what).isEqualTo(before + 3);
        assertThat(soon(() -> listener.open() == 0)).as("ssl_mode=" + mode + ", " + what + ": sockets still open").isTrue();
    }

    private static Duration timeToFail(FakeOracleListener called) {
        long start = System.nanoTime();
        assertThatThrownBy(() -> OracleTransport.open(OracleOptions.jdbcUrl(HOST + ":" + called.port(), "svc", null),
                ExternalJdbc.properties(options(called, null), "u", "p"), InetAddress::getAllByName, policy(), false, SHORT))
                .isInstanceOf(SQLException.class);
        return Duration.ofNanos(System.nanoTime() - start);
    }

    private static boolean soon(BooleanSupplier condition) throws InterruptedException {
        for (int i = 0; i < 80 && !condition.getAsBoolean(); i++) {
            Thread.sleep(100);
        }
        return condition.getAsBoolean();
    }

    private static String protocol(String mode) {
        return mode == null ? "tcp" : "tcps";
    }

    private static FakeOracleListener listener(String mode, FakeOracleListener.Answer answer) throws Exception {
        return mode == null ? FakeOracleListener.clear(answer) : FakeOracleListener.tls(answer);
    }

    private static DestinationPolicy policy() {
        return DestinationPolicy.of(HOST + "/32");
    }

    /** Through the production path: whatever the driver throws, the answer of the API is the same. */
    private static void assertUnavailable(FakeOracleListener listener, String mode) {
        assertUnavailable(options(listener, mode), InetAddress::getAllByName, policy());
    }

    private static void assertUnavailable(OracleOptions options, ExternalJdbc.Resolver resolver, DestinationPolicy policy) {
        assertThatThrownBy(() -> ExternalJdbc.connect("dw-1", options, "u", "p", resolver, ExternalJdbc.DRIVER_MANAGER, policy))
                .isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("DATAWAREHOUSE_UNAVAILABLE"));
    }

    private static OracleOptions options(FakeOracleListener listener, String mode) {
        OracleOptions o = new OracleOptions();
        // An address, not a name: the driver alone can dial it, so what stops the redirect is the rule under test.
        o.setHost(HOST);
        o.setPort(listener.port());
        o.setDatabase("svc");
        o.setSslMode(mode);
        return o;
    }
}
