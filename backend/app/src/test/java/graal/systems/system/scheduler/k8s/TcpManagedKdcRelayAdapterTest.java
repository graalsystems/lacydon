package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.BadGatewayException;
import graal.systems.core.ServiceUnavailableException;
import graal.systems.system.KdcProxyMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Lot KG2c: the TCP leg of the KKDCP relay against a real local TCP server — message written as is (prefix included),
 * a response read by its length, bounded timeouts and sizes, capped in-flight exchanges.
 */
class TcpManagedKdcRelayAdapterTest {

    private ServerSocket server;

    @AfterEach
    void close() throws IOException {
        if (this.server != null) {
            this.server.close();
        }
    }

    /** A one-connection-at-a-time server: reads a framed message, then {@code reply} writes what it wants. */
    private int serve(BiConsumer<byte[], OutputStream> reply) throws IOException {
        this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(() -> {
            while (!this.server.isClosed()) {
                try (Socket socket = this.server.accept()) {
                    DataInputStream in = new DataInputStream(socket.getInputStream());
                    int length = in.readInt();
                    byte[] body = new byte[length];
                    in.readFully(body);
                    reply.accept(body, socket.getOutputStream());
                } catch (IOException e) {
                    // closed
                }
            }
        });
        return this.server.getLocalPort();
    }

    private static TcpManagedKdcRelayAdapter relay(Duration timeout, int max) {
        return new TcpManagedKdcRelayAdapter(Duration.ofSeconds(2), timeout, max);
    }

    @Test
    @DisplayName("one exchange: the message goes as is, the response comes back framed (4-byte prefix included)")
    void exchanges() throws Exception {
        int port = serve((body, out) -> {
            try {
                byte[] reply = new byte[body.length * 2];
                System.arraycopy(body, 0, reply, 0, body.length);
                out.write(KdcProxyMessage.frame(reply));
                out.flush();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        byte[] request = KdcProxyMessage.frame(new byte[]{1, 2, 3});
        byte[] reply = relay(Duration.ofSeconds(5), 4).exchange("127.0.0.1", port, request).block(Duration.ofSeconds(10));
        assertThat(reply).isEqualTo(KdcProxyMessage.frame(new byte[]{1, 2, 3, 0, 0, 0}));
    }

    @Test
    @DisplayName("silent KDC: 502 KERBEROS_KDC_UNREACHABLE at the timeout; KDC hanging up; closed port; response too long or with reserved bit")
    void failures() throws Exception {
        CountDownLatch never = new CountDownLatch(1);
        int silent = serve((body, out) -> {
            try {
                never.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        byte[] request = KdcProxyMessage.frame(new byte[]{1});
        long start = System.nanoTime();
        assertThatThrownBy(() -> relay(Duration.ofMillis(800), 4).exchange("127.0.0.1", silent, request).block(Duration.ofSeconds(10)))
                .isInstanceOf(BadGatewayException.class).hasMessageContaining("KERBEROS_KDC_UNREACHABLE");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
        never.countDown();
        close();

        int hangsUp = serve((body, out) -> {
        });
        assertThatThrownBy(() -> relay(Duration.ofSeconds(2), 4).exchange("127.0.0.1", hangsUp, request).block(Duration.ofSeconds(10)))
                .isInstanceOf(BadGatewayException.class);
        close();

        int tooLong = serve((body, out) -> {
            try {
                out.write(new byte[]{0, 2, 0, 0});
                out.flush();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        assertThatThrownBy(() -> relay(Duration.ofSeconds(2), 4).exchange("127.0.0.1", tooLong, request).block(Duration.ofSeconds(10)))
                .isInstanceOf(BadGatewayException.class);
        close();

        int reserved = serve((body, out) -> {
            try {
                out.write(new byte[]{(byte) 0x80, 0, 0, 1, 9});
                out.flush();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        assertThatThrownBy(() -> relay(Duration.ofSeconds(2), 4).exchange("127.0.0.1", reserved, request).block(Duration.ofSeconds(10)))
                .isInstanceOf(BadGatewayException.class);
        int closedPort = this.server.getLocalPort();
        close();
        assertThatThrownBy(() -> relay(Duration.ofSeconds(2), 4).exchange("127.0.0.1", closedPort, request).block(Duration.ofSeconds(10)))
                .isInstanceOf(BadGatewayException.class);
    }

    @Test
    @DisplayName("badly framed message: refused without connecting; beyond max-concurrent exchanges in flight: 503 KERBEROS_KDC_PROXY_BUSY")
    void boundedInFlight() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        int slow = serve((body, out) -> {
            try {
                release.await(10, TimeUnit.SECONDS);
                out.write(KdcProxyMessage.frame(new byte[]{7}));
                out.flush();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        TcpManagedKdcRelayAdapter relay = relay(Duration.ofSeconds(8), 1);
        assertThatThrownBy(() -> relay.exchange("127.0.0.1", slow, new byte[]{0, 0, 0, 9, 1}).block(Duration.ofSeconds(5)))
                .isInstanceOf(KdcProxyMessage.Invalid.class);
        var first = relay.exchange("127.0.0.1", slow, KdcProxyMessage.frame(new byte[]{1})).toFuture();
        Thread.sleep(300);
        assertThatThrownBy(() -> relay.exchange("127.0.0.1", slow, KdcProxyMessage.frame(new byte[]{2})).block(Duration.ofSeconds(5)))
                .isInstanceOf(ServiceUnavailableException.class).hasMessageContaining("KERBEROS_KDC_PROXY_BUSY");
        release.countDown();
        assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(KdcProxyMessage.frame(new byte[]{7}));
    }

    @Test
    @DisplayName("KG2c review: a CANCELLED request keeps its slot while its thread reads; at most 8 exchanges in flight to ONE KDC")
    void placesBoundTheThreadsNotTheRequests() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        int silent = serve((body, out) -> {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        TcpManagedKdcRelayAdapter one = relay(Duration.ofSeconds(3), 1);
        // Cancelled at once (a client that hangs up): its thread still reads, its place is still taken.
        var cancelled = one.exchange("127.0.0.1", silent, KdcProxyMessage.frame(new byte[]{1})).subscribe(r -> { }, e -> { });
        Thread.sleep(300);
        cancelled.dispose();
        Thread.sleep(100);
        assertThatThrownBy(() -> one.exchange("127.0.0.1", silent, KdcProxyMessage.frame(new byte[]{2})).block(Duration.ofSeconds(5)))
                .isInstanceOf(ServiceUnavailableException.class).hasMessageContaining("KERBEROS_KDC_PROXY_BUSY");

        TcpManagedKdcRelayAdapter many = relay(Duration.ofSeconds(3), 64);
        for (int i = 0; i < TcpManagedKdcRelayAdapter.MAX_PER_KDC; i++) {
            many.exchange("127.0.0.1", silent, KdcProxyMessage.frame(new byte[]{3})).subscribe(r -> { }, e -> { });
        }
        Thread.sleep(300);
        assertThatThrownBy(() -> many.exchange("127.0.0.1", silent, KdcProxyMessage.frame(new byte[]{4})).block(Duration.ofSeconds(5)))
                .isInstanceOf(ServiceUnavailableException.class);
        release.countDown();
    }

    /** What the n-th connection (from 1) gets: the framed message read, then {@code reply} writes what it wants or hangs up. */
    @FunctionalInterface
    private interface PerConnection {
        void reply(int connection, byte[] body, OutputStream out, Socket socket) throws IOException;
    }

    private final AtomicInteger connections = new AtomicInteger();

    private int servePerConnection(PerConnection reply) throws IOException {
        this.connections.set(0);
        this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(() -> {
            while (!this.server.isClosed()) {
                try (Socket socket = this.server.accept()) {
                    int n = this.connections.incrementAndGet();
                    DataInputStream in = new DataInputStream(socket.getInputStream());
                    int length = in.readInt();
                    byte[] body = new byte[length];
                    in.readFully(body);
                    reply.reply(n, body, socket.getOutputStream(), socket);
                } catch (IOException e) {
                    // closed
                }
            }
        });
        return this.server.getLocalPort();
    }

    @Test
    @DisplayName("2026-11-26: a departing KDC pod (rollout) hangs up before any response — ONE new attempt, the same message, and the next one's response")
    void oneNewTryWhenTheKdcHangsUpBeforeAnyReply() throws Exception {
        byte[] request = KdcProxyMessage.frame(new byte[]{5, 6, 7});
        java.util.List<byte[]> received = new java.util.concurrent.CopyOnWriteArrayList<>();
        int port = servePerConnection((n, body, out, socket) -> {
            received.add(body);
            if (n == 1) {
                socket.setSoLinger(true, 0); // RST, as a krb5kdc stopped by SIGTERM
                return;
            }
            out.write(KdcProxyMessage.frame(new byte[]{9, 9}));
            out.flush();
        });
        long start = System.nanoTime();
        byte[] reply = relay(Duration.ofSeconds(5), 4).exchange("127.0.0.1", port, request).block(Duration.ofSeconds(10));
        assertThat(reply).isEqualTo(KdcProxyMessage.frame(new byte[]{9, 9}));
        assertThat(this.connections.get()).as("two connections: the attempt, then ONE new attempt").isEqualTo(2);
        assertThat(received).hasSize(2).allSatisfy(body -> assertThat(body).isEqualTo(new byte[]{5, 6, 7}));
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(TcpManagedKdcRelayAdapter.RETRY_PAUSE_MS));
    }

    @Test
    @DisplayName("2026-11-26: a KDC still unreachable — two attempts, not three, then 502 KERBEROS_KDC_UNREACHABLE")
    void theNewTryIsOnlyOne() throws Exception {
        int port = servePerConnection((n, body, out, socket) -> socket.setSoLinger(true, 0));
        assertThatThrownBy(() -> relay(Duration.ofSeconds(5), 4).exchange("127.0.0.1", port, KdcProxyMessage.frame(new byte[]{1})).block(Duration.ofSeconds(10)))
                .isInstanceOf(BadGatewayException.class).hasMessageContaining("KERBEROS_KDC_UNREACHABLE");
        assertThat(this.connections.get()).isEqualTo(TcpManagedKdcRelayAdapter.MAX_ATTEMPTS).isEqualTo(2);

        // A refused connection (nothing listens any more): the same rule, bounded in time.
        int closedPort = this.server.getLocalPort();
        close();
        long start = System.nanoTime();
        assertThatThrownBy(() -> relay(Duration.ofSeconds(5), 4).exchange("127.0.0.1", closedPort, KdcProxyMessage.frame(new byte[]{1})).block(Duration.ofSeconds(10)))
                .isInstanceOf(BadGatewayException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
    }

    @Test
    @DisplayName("2026-11-26: a response that has STARTED is never replayed (cut midway, or malformed): 502 after ONE connection")
    void anAnsweredRequestIsNeverReplayed() throws Exception {
        int partial = servePerConnection((n, body, out, socket) -> {
            out.write(new byte[]{0, 0}); // half of the length, then the connection goes
            out.flush();
            socket.setSoLinger(true, 0);
        });
        assertThatThrownBy(() -> relay(Duration.ofSeconds(5), 4).exchange("127.0.0.1", partial, KdcProxyMessage.frame(new byte[]{1})).block(Duration.ofSeconds(10)))
                .isInstanceOf(BadGatewayException.class);
        assertThat(this.connections.get()).as("response started: no new attempt").isEqualTo(1);
        close();

        int halfBody = servePerConnection((n, body, out, socket) -> {
            out.write(new byte[]{0, 0, 0, 8, 1, 2});
            out.flush();
        });
        assertThatThrownBy(() -> relay(Duration.ofSeconds(5), 4).exchange("127.0.0.1", halfBody, KdcProxyMessage.frame(new byte[]{1})).block(Duration.ofSeconds(10)))
                .isInstanceOf(BadGatewayException.class);
        assertThat(this.connections.get()).isEqualTo(1);
        close();

        int reserved = servePerConnection((n, body, out, socket) -> {
            out.write(new byte[]{(byte) 0x80, 0, 0, 1, 9});
            out.flush();
        });
        assertThatThrownBy(() -> relay(Duration.ofSeconds(5), 4).exchange("127.0.0.1", reserved, KdcProxyMessage.frame(new byte[]{1})).block(Duration.ofSeconds(10)))
                .isInstanceOf(BadGatewayException.class);
        assertThat(this.connections.get()).as("the KDC answered (badly): no new attempt").isEqualTo(1);
    }

    @Test
    @DisplayName("2026-11-26: below the minimum budget of the overall timeout, no new attempt; the overall timeout is never exceeded")
    void theNewTryStaysWithinTheTimeout() throws Exception {
        int port = servePerConnection((n, body, out, socket) -> socket.setSoLinger(true, 0));
        Duration timeout = Duration.ofMillis(TcpManagedKdcRelayAdapter.RETRY_MIN_BUDGET_MS - 200);
        long start = System.nanoTime();
        assertThatThrownBy(() -> relay(timeout, 4).exchange("127.0.0.1", port, KdcProxyMessage.frame(new byte[]{1})).block(Duration.ofSeconds(10)))
                .isInstanceOf(BadGatewayException.class);
        assertThat(this.connections.get()).isEqualTo(1);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(timeout.plusMillis(500));

        // A KDC that never answers: the read waits the whole timeout, nothing is left for a new try.
        close();
        CountDownLatch never = new CountDownLatch(1);
        int silent = servePerConnection((n, body, out, socket) -> {
            try {
                never.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        start = System.nanoTime();
        assertThatThrownBy(() -> relay(Duration.ofSeconds(2), 4).exchange("127.0.0.1", silent, KdcProxyMessage.frame(new byte[]{1})).block(Duration.ofSeconds(10)))
                .isInstanceOf(BadGatewayException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(2_800));
        assertThat(this.connections.get()).isEqualTo(1);
        never.countDown();
    }

    @Test
    @DisplayName("2026-11-27: an exceeded CONNECT timeout is not retried (nothing answers at this address): 502 after a single connect-timeout")
    void aConnectTimeoutIsNotTriedAgain() throws Exception {
        // A listener that never accepts, its queue full: Linux drops the next SYNs, and a connect times out.
        try (ServerSocket full = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            java.util.List<Socket> fillers = new java.util.ArrayList<>();
            try {
                boolean timesOut = false;
                for (int i = 0; i < 8 && !timesOut; i++) {
                    Socket socket = new Socket();
                    try {
                        socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), full.getLocalPort()), 300);
                        fillers.add(socket);
                    } catch (SocketTimeoutException e) {
                        timesOut = true;
                        socket.close();
                    }
                }
                assumeTrue(timesOut, "this system does not drop the SYNs of a full accept queue: no connect timeout can be simulated");
                Duration connectTimeout = Duration.ofMillis(800);
                TcpManagedKdcRelayAdapter relay = new TcpManagedKdcRelayAdapter(connectTimeout, Duration.ofSeconds(5), 4);
                long start = System.nanoTime();
                assertThatThrownBy(() -> relay.exchange("127.0.0.1", full.getLocalPort(), KdcProxyMessage.frame(new byte[]{1})).block(Duration.ofSeconds(10)))
                        .isInstanceOf(BadGatewayException.class).hasMessageContaining("KERBEROS_KDC_UNREACHABLE");
                Duration took = Duration.ofNanos(System.nanoTime() - start);
                assertThat(took).as("the connect did wait for its timeout").isGreaterThanOrEqualTo(connectTimeout.minusMillis(100));
                assertThat(took).as("a single connect-timeout, without a pause or a second attempt (%d + %d + %d ms with)", connectTimeout.toMillis(),
                                TcpManagedKdcRelayAdapter.RETRY_PAUSE_MS, connectTimeout.toMillis())
                        .isLessThan(connectTimeout.plusMillis(TcpManagedKdcRelayAdapter.RETRY_PAUSE_MS + 300));
            } finally {
                for (Socket socket : fillers) {
                    socket.close();
                }
            }
        }
    }
}
