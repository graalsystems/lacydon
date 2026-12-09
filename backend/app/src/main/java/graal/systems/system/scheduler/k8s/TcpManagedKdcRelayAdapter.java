package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.ServiceUnavailableException;
import graal.systems.core.reactive.Blocking;
import graal.systems.system.KdcProxyMessage;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.ManagedKdcRelayAdapter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * The TCP leg of the KKDCP relay (lot KG2c): one connection per exchange to the Service of the KDC, the message written
 * as received (its 4-octet length included), one reply read — its length first, at most {@link KdcProxyMessage#MAX_REPLY}
 * — then the connection closed. A blocking socket on {@code boundedElastic} ({@link Blocking}), bounded: connection
 * ({@code connect-timeout}), whole exchange ({@code timeout}, each read gets what remains), and at most
 * {@code max-concurrent} exchanges in flight on the replica and {@value #MAX_PER_KDC} towards one KDC (beyond: 503
 * {@code KERBEROS_KDC_PROXY_BUSY}, nothing sent).
 * <p>
 * ONE new try (ADR 0114, « Précision du 2026-11-26 — un 502 du relais KKDCP pendant un rollout ») when an attempt fails at the
 * transport BEFORE the first octet of a reply — connection refused or reset, the KDC hanging up — and at least
 * {@value #RETRY_MIN_BUDGET_MS} ms of the whole {@code timeout} remain, after {@value #RETRY_PAUSE_MS} ms: a new connection to
 * the Service, which the cluster may route to another pod. A rollout of the KDC (a new list of principals, {@code sso_users})
 * stops the old pod while its endpoint leaves the Service — a connection opened in that window reaches a pod that is
 * going away (502 {@code KERBEROS_KDC_UNREACHABLE} seen once on dev, 2026-11-26, `kg2f-dev.sh`). Never after a reply has
 * started (an answered request is never replayed), nor on a malformed reply (the KDC answered), nor after a CONNECT
 * timeout (revue du relais, 2026-11-27: nothing answers at that address, a second {@code connect-timeout} would only hold
 * the thread and the places longer). The message reaches the relay only as an AS-REQ or a TGS-REQ
 * ({@link KdcProxyMessage#decode}: krb5kdc hangs up on anything else, which would otherwise buy a new try at will).
 * <p>
 * Sending it again as received is safe because of the KDC's own settings, not because Kerberos is idempotent nor because
 * of MIT's lookaside cache (in the memory of ONE process: the new try is meant to reach another pod). An AS-REQ whose
 * pre-authentication fails counts towards the lockout of the principal, and a granted one writes its last success
 * — so the image renders {@code disable_lockout = true} and {@code disable_last_success = true} in {@code [dbdefaults]}
 * ({@code runtime-images/kdc/graal-kdc.sh}, frozen by {@code ManagedKdcImageSettingsTest}): a replayed request neither
 * locks a principal nor writes to the database. With those two settings, each request is answered on its own (a new
 * ticket for a replayed one) and the client keeps the reply it receives. The whole exchange, the new try included, stays
 * within {@code timeout}.
 * Nothing of the bytes is logged, only the host and the kind of failure.
 */
@Slf4j
@Component
public class TcpManagedKdcRelayAdapter implements ManagedKdcRelayAdapter {

    /** At most this many exchanges in flight towards ONE KDC (revue KG2c n° 2 : un KDC muet ne prend pas toutes les places). */
    static final int MAX_PER_KDC = 8;
    /** At most this many attempts per exchange: the first, then ONE new try (refused, reset or hung up before any reply octet). */
    static final int MAX_ATTEMPTS = 2;
    /** The pause before the new try (a new connection, maybe another pod of the Service). */
    static final long RETRY_PAUSE_MS = 250;
    /** No new try when less than this remains of the whole {@code timeout}. */
    static final long RETRY_MIN_BUDGET_MS = 1_000;
    /** One warning per KDC per minute at most: the relay is anonymous, a dead KDC must not flood the log. */
    private static final Duration WARN_EVERY = Duration.ofMinutes(1);

    private final Duration connectTimeout;
    private final Duration timeout;
    private final Semaphore inFlight;
    private final java.util.concurrent.ConcurrentHashMap<String, Semaphore> perKdc = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, Long> warned = new java.util.concurrent.ConcurrentHashMap<>();

    @Autowired
    public TcpManagedKdcRelayAdapter(@Value("${graal.kerberos.kdcproxy.connect-timeout:PT3S}") Duration connectTimeout,
                                     @Value("${graal.kerberos.kdcproxy.timeout:PT10S}") Duration timeout,
                                     @Value("${graal.kerberos.kdcproxy.max-concurrent:64}") int maxConcurrent) {
        if (connectTimeout.isNegative() || connectTimeout.isZero() || timeout.isNegative() || timeout.isZero() || maxConcurrent <= 0) {
            throw new IllegalArgumentException("graal.kerberos.kdcproxy : connect-timeout, timeout et max-concurrent doivent être positifs");
        }
        this.connectTimeout = connectTimeout;
        this.timeout = timeout;
        this.inFlight = new Semaphore(maxConcurrent);
    }

    /**
     * The places are taken and given back INSIDE the blocking call (revue KG2c n° 1) : a request cancelled while its thread
     * is still blocked in a read keeps its place until the read ends — the places bound the threads, not the requests.
     */
    @Override
    public Mono<byte[]> exchange(String host, int port, byte[] framedRequest) {
        return Mono.defer(() -> {
            KdcProxyMessage.checkFraming(framedRequest, KdcProxyMessage.MAX_REQUEST, "kerb-message");
            return Blocking.call(() -> {
                Semaphore kdc = this.perKdc.computeIfAbsent(host + ":" + port, k -> new Semaphore(MAX_PER_KDC));
                if (!this.inFlight.tryAcquire()) {
                    throw busy(host, "plafond de la réplique");
                }
                try {
                    if (!kdc.tryAcquire()) {
                        throw busy(host, "plafond du KDC");
                    }
                    try {
                        return exchangeNow(host, port, framedRequest);
                    } finally {
                        kdc.release();
                    }
                } finally {
                    this.inFlight.release();
                }
            });
        });
    }

    private InternalException busy(String host, String which) {
        warnOnce(host, "relais KKDCP : requête vers " + host + " refusée (" + which + " d'échanges en vol)");
        return new ServiceUnavailableException(StandardErrorCodes.KERBEROS_KDC_PROXY_BUSY.getError(), 1);
    }

    private void warnOnce(String host, String message) {
        long now = System.nanoTime();
        Long last = this.warned.get(host);
        if (last == null || now - last > WARN_EVERY.toNanos()) {
            this.warned.put(host, now);
            log.warn("{}", message);
        } else {
            log.debug("{}", message);
        }
        if (this.warned.size() > 10_000) {
            this.warned.clear();
        }
    }

    private byte[] exchangeNow(String host, int port, byte[] framedRequest) {
        long deadline = System.nanoTime() + this.timeout.toNanos();
        for (int attempt = 1; ; attempt++) {
            Progress progress = new Progress();
            try {
                return exchangeOnce(host, port, framedRequest, deadline, progress);
            } catch (InternalException e) {
                throw e;
            } catch (java.net.UnknownHostException e) {
                throw unreachable(host, "nom inconnu");
            } catch (IOException e) {
                long left = (deadline - System.nanoTime()) / 1_000_000L;
                boolean connectTimedOut = e instanceof SocketTimeoutException && !progress.connected;
                if (attempt < MAX_ATTEMPTS && !progress.replied && !connectTimedOut && left >= RETRY_MIN_BUDGET_MS) {
                    log.debug("relais KKDCP : {} vers {} avant toute réponse, nouvel essai", e.getClass().getSimpleName(), host);
                    pause(Math.min(RETRY_PAUSE_MS, left - RETRY_MIN_BUDGET_MS / 2));
                    continue;
                }
                String why = e instanceof SocketTimeoutException ? "délai dépassé" : e.getClass().getSimpleName();
                throw unreachable(host, attempt > 1 ? why + ", après un nouvel essai" : why);
            } catch (RuntimeException e) {
                throw unreachable(host, e.getClass().getSimpleName());
            }
        }
    }

    /**
     * Whether the connection was established (a connect timeout is never tried again) and whether an octet of the reply
     * has been read (from then on, the exchange is never tried again).
     */
    private static final class Progress {
        private boolean connected;
        private boolean replied;
    }

    private static void pause(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            TimeUnit.MILLISECONDS.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("relais KKDCP interrompu", e);
        }
    }

    private byte[] exchangeOnce(String host, int port, byte[] framedRequest, long deadline, Progress progress) throws IOException {
        long left = (deadline - System.nanoTime()) / 1_000_000L;
        if (left <= 0) {
            throw new SocketTimeoutException("deadline");
        }
        try (Socket socket = new Socket()) {
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(host, port), (int) Math.max(1, Math.min(this.connectTimeout.toMillis(), left)));
            progress.connected = true;
            OutputStream out = socket.getOutputStream();
            out.write(framedRequest);
            out.flush();
            InputStream in = socket.getInputStream();
            byte[] prefix = readFully(socket, in, 4, deadline, progress);
            if ((prefix[0] & 0x80) != 0) {
                throw unreachable(host, "longueur TCP à bit réservé");
            }
            long length = KdcProxyMessage.tcpLength(prefix);
            if (length <= 0 || length > KdcProxyMessage.MAX_REPLY - 4L) {
                throw unreachable(host, "réponse de " + length + " octets");
            }
            byte[] body = readFully(socket, in, (int) length, deadline, progress);
            byte[] framed = new byte[body.length + 4];
            System.arraycopy(prefix, 0, framed, 0, 4);
            System.arraycopy(body, 0, framed, 4, body.length);
            return framed;
        }
    }

    private static byte[] readFully(Socket socket, InputStream in, int length, long deadline, Progress progress) throws IOException {
        byte[] buffer = new byte[length];
        int read = 0;
        while (read < length) {
            long remaining = (deadline - System.nanoTime()) / 1_000_000L;
            if (remaining <= 0) {
                throw new SocketTimeoutException("deadline");
            }
            socket.setSoTimeout((int) Math.min(Integer.MAX_VALUE, remaining));
            int n = in.read(buffer, read, length - read);
            if (n < 0) {
                throw new IOException("connection closed by the KDC");
            }
            if (n > 0) {
                progress.replied = true;
            }
            read += n;
        }
        return buffer;
    }

    private InternalException unreachable(String host, String why) {
        warnOnce(host, "relais KKDCP : le KDC " + host + " n'a pas répondu (" + why + ")");
        return StandardErrorCodes.KERBEROS_KDC_UNREACHABLE.badGateway();
    }
}
