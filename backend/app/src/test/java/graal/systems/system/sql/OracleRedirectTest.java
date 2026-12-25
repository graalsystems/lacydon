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
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.Date;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What a HOSTILE Oracle listener can ask of the driver: a REDIRECT to another address (TNS packet type 5). The
 * listener here is a few lines that answer the real driver with that packet (ADR 0141): neither an internal address
 * nor a clear protocol may follow.
 */
class OracleRedirectTest {

    @Test
    @DisplayName("redirect to an internal address: the driver never dials it (in clear and over tcps)")
    void redirectToAnInternalAddress() throws Exception {
        for (String mode : new String[]{null, "require"}) {
            try (Trap trap = new Trap(InetAddress.getByName("127.0.0.1"));
                 ServerSocket listener = listener(mode != null)) {
                redirect(listener, "(DESCRIPTION=(ADDRESS=(PROTOCOL=" + (mode == null ? "tcp" : "tcps")
                        + ")(HOST=127.0.0.1)(PORT=" + trap.port() + ")))");
                assertUnreachable(listener, mode);
                assertThat(trap.reached()).as("ssl_mode=" + mode).isZero();
            }
        }
    }

    @Test
    @DisplayName("require, redirected to a clear address: the driver refuses, nothing goes there")
    void redirectToClear() throws Exception {
        try (Trap trap = new Trap(address()); ServerSocket listener = listener(true)) {
            redirect(listener, "(DESCRIPTION=(ADDRESS=(PROTOCOL=tcp)(HOST=" + address().getHostAddress()
                    + ")(PORT=" + trap.port() + ")))");
            assertUnreachable(listener, "require");
            assertThat(trap.reached()).isZero();
        }
    }

    private static void assertUnreachable(ServerSocket listener, String mode) {
        OracleOptions o = new OracleOptions();
        // An address, not a name: the driver alone can dial it, so what stops the redirect is the rule under test.
        o.setHost(address().getHostAddress());
        o.setPort(listener.getLocalPort());
        o.setDatabase("svc");
        o.setSslMode(mode);
        ExternalJdbc.Resolver resolver = name -> new InetAddress[]{InetAddress.getByName(name)};
        assertThatThrownBy(() -> ExternalJdbc.connect("dw-1", o, "u", "p", resolver, ExternalJdbc.DRIVER_MANAGER,
                DestinationPolicy.of(address().getHostAddress() + "/32")))
                .isInstanceOf(InternalException.class);
    }

    /** Answers the first packet of one client with a REDIRECT to {@code descriptor}. */
    private static void redirect(ServerSocket listener, String descriptor) {
        Thread.ofVirtual().start(() -> {
            try (Socket client = listener.accept()) {
                client.getInputStream().read(new byte[8192]);
                byte[] data = descriptor.getBytes(StandardCharsets.US_ASCII);
                // length, checksum, type 5 (REDIRECT), flags, header checksum, data length, data
                ByteBuffer packet = ByteBuffer.allocate(10 + data.length);
                packet.putShort((short) (10 + data.length)).putShort((short) 0).put((byte) 5).put((byte) 0)
                        .putShort((short) 0).putShort((short) data.length).put(data);
                client.getOutputStream().write(packet.array());
                client.getOutputStream().flush();
                client.getInputStream().read(new byte[8192]);
            } catch (IOException e) {
                // The client hung up: what is asserted is what reached the trap.
            }
        });
    }

    /** A port that counts who connects to it. */
    private static final class Trap implements AutoCloseable {
        private final ServerSocket socket;
        private final AtomicInteger connections = new AtomicInteger();
        private final Thread thread;

        Trap(InetAddress address) throws IOException {
            this.socket = new ServerSocket(0, 5, address);
            this.thread = Thread.ofPlatform().daemon().start(() -> {
                while (!this.socket.isClosed()) {
                    try (Socket s = this.socket.accept()) {
                        this.connections.incrementAndGet();
                    } catch (IOException e) {
                        return;
                    }
                }
            });
        }

        int port() {
            return this.socket.getLocalPort();
        }

        int reached() throws InterruptedException {
            this.thread.join(500);
            return this.connections.get();
        }

        @Override
        public void close() throws IOException {
            this.socket.close();
        }
    }

    private static ServerSocket listener(boolean tls) throws Exception {
        if (!tls) {
            return new ServerSocket(0, 5, address());
        }
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair key = generator.generateKeyPair();
        long now = System.currentTimeMillis();
        X509Certificate certificate = new JcaX509CertificateConverter().getCertificate(
                new JcaX509v3CertificateBuilder(new X500Name("CN=db.example"), BigInteger.ONE,
                        new Date(now - 3_600_000), new Date(now + 86_400_000), new X500Name("CN=db.example"),
                        key.getPublic()).build(new JcaContentSignerBuilder("SHA256withRSA").build(key.getPrivate())));
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setKeyEntry("server", key.getPrivate(), "changeit".toCharArray(), new Certificate[]{certificate});
        KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(store, "changeit".toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(managers.getKeyManagers(), null, null);
        return context.getServerSocketFactory().createServerSocket(0, 5, address());
    }

    /** A non-loopback private address of this machine, which the operator's exception can open. */
    private static InetAddress address() {
        try {
            for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (nic.isUp() && !nic.isLoopback()) {
                    for (InetAddress a : Collections.list(nic.getInetAddresses())) {
                        if (a instanceof java.net.Inet4Address && a.isSiteLocalAddress()) {
                            return a;
                        }
                    }
                }
            }
        } catch (java.net.SocketException e) {
            throw new IllegalStateException(e);
        }
        Assumptions.abort("no private IPv4 address on this machine");
        return null;
    }
}
