package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.Assumptions;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.math.BigInteger;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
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

/**
 * An Oracle listener reduced to its answer to the first packet: that is all the driver needs to be sent elsewhere.
 * Also a plain port that counts who comes ({@link #count}).
 */
final class FakeOracleListener implements AutoCloseable {

    /** What it does with a client whose first packet was read. */
    @FunctionalInterface
    interface Answer {
        void to(Socket client) throws Exception;
    }

    private final ServerSocket socket;
    private final AtomicInteger clients = new AtomicInteger();
    private final AtomicInteger open = new AtomicInteger();
    private volatile String firstPacket = "";
    private final X509Certificate certificate;

    private FakeOracleListener(ServerSocket socket, Answer answer) {
        this(socket, answer, null);
    }

    private FakeOracleListener(ServerSocket socket, Answer answer, X509Certificate certificate) {
        this.socket = socket;
        this.certificate = certificate;
        Thread.ofPlatform().daemon().start(() -> {
            while (!socket.isClosed()) {
                try {
                    Socket client = socket.accept();
                    this.clients.incrementAndGet();
                    this.open.incrementAndGet();
                    Thread.ofVirtual().start(() -> serve(client, answer));
                } catch (IOException e) {
                    return;
                }
            }
        });
    }

    private void serve(Socket client, Answer answer) {
        try (client) {
            if (answer != null) {
                byte[] packet = new byte[8192];
                int length = client.getInputStream().read(packet);
                this.firstPacket = new String(packet, 0, Math.max(length, 0), StandardCharsets.US_ASCII);
                answer.to(client);
                while (client.getInputStream().read(new byte[8192]) >= 0) {
                    // Until the driver hangs up.
                }
            }
        } catch (Exception e) {
            // The driver hung up: what is asserted is who came, and who is still there.
        } finally {
            this.open.decrementAndGet();
        }
    }

    static FakeOracleListener clear(Answer answer) throws Exception {
        return new FakeOracleListener(new ServerSocket(0, 50, address()), answer);
    }

    static FakeOracleListener tls(Answer answer) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair key = generator.generateKeyPair();
        long now = System.currentTimeMillis();
        X509Certificate certificate = new JcaX509CertificateConverter().getCertificate(
                new JcaX509v3CertificateBuilder(new X500Name("CN=db.example"), BigInteger.ONE,
                        new Date(now - 3_600_000), new Date(now + 86_400_000), new X500Name("CN=db.example"),
                        key.getPublic()).build(new JcaContentSignerBuilder("SHA256withRSA").build(key.getPrivate())));
        KeyStore store = KeyStore.getInstance("PKCS12", "SunJSSE");
        store.load(null, null);
        store.setKeyEntry("server", key.getPrivate(), "changeit".toCharArray(), new Certificate[]{certificate});
        KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(store, "changeit".toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(managers.getKeyManagers(), null, null);
        return new FakeOracleListener(context.getServerSocketFactory().createServerSocket(0, 50, address()), answer, certificate);
    }

    /** A port that hangs up at once on whoever comes. */
    static FakeOracleListener count(InetAddress address) throws IOException {
        return new FakeOracleListener(new ServerSocket(0, 50, address), null);
    }

    /** A REDIRECT (TNS packet type 5) to {@code descriptor}. */
    static Answer redirect(String descriptor) {
        return client -> {
            client.getOutputStream().write(redirection(descriptor));
            client.getOutputStream().flush();
        };
    }

    static byte[] redirection(String descriptor) {
        byte[] text = descriptor.getBytes(StandardCharsets.US_ASCII);
        return packet(5, ByteBuffer.allocate(2 + text.length).putShort((short) text.length).put(text).array());
    }

    /** An ACCEPT (type 2) without the optional services: the driver goes on with its own protocol. */
    static byte[] acceptance() {
        ByteBuffer data = ByteBuffer.allocate(24).putShort((short) 313).putShort((short) 0).putShort((short) 8192)
                .putShort((short) 32767).putShort((short) 1);
        data.put(14, (byte) 4).put(15, (byte) 10);
        return packet(2, data.array());
    }

    static byte[] packet(int type, byte[] data) {
        return packet(type, 0, data);
    }

    /** Length, checksum, type, flags, header checksum, data. */
    static byte[] packet(int type, int flags, byte[] data) {
        return ByteBuffer.allocate(8 + data.length).putShort((short) (8 + data.length)).putShort((short) 0)
                .put((byte) type).put((byte) flags).putShort((short) 0).put(data).array();
    }

    int port() {
        return this.socket.getLocalPort();
    }

    /** Self-signed, for {@code db.example}. */
    X509Certificate certificate() {
        return this.certificate;
    }

    /** Who came, once those on their way had the time to. */
    int clients() throws InterruptedException {
        Thread.sleep(300);
        return this.clients.get();
    }

    /** What the last client said first: a CONNECT packet, whose end is its connect descriptor. */
    String firstPacket() {
        return this.firstPacket;
    }

    /** Who is still connected. */
    int open() {
        return this.open.get();
    }

    @Override
    public void close() throws IOException {
        this.socket.close();
    }

    /** A non-loopback private address of this machine, which the operator's exception can open. */
    static InetAddress address() {
        try {
            for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (nic.isUp() && !nic.isLoopback()) {
                    for (InetAddress a : Collections.list(nic.getInetAddresses())) {
                        if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                            return a;
                        }
                    }
                }
            }
        } catch (SocketException e) {
            throw new IllegalStateException(e);
        }
        Assumptions.abort("no private IPv4 address on this machine");
        return null;
    }
}
