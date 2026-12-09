package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Run INSIDE a pod {@code app: graal-api} of the simulated platform namespace by {@link ManagedKdcRelayRolloutK3dLiveTest}
 * (image of graal-api, this class and {@link TcpManagedKdcRelayAdapter} of the branch first on the classpath): sends an
 * AS-REQ to the Service of the managed KDC in a loop, each time twice — once by ONE raw TCP attempt (the relay before
 * 2026-11-26), once by the relay of the branch ({@code TcpManagedKdcRelayAdapter#exchange}) — and prints one line per
 * failure and a summary. Any reply of the KDC counts (a KRB-ERROR « principal unknown » is a reply): only the transport is
 * measured. Stops when {@code /tmp/stop} exists or after {@code max-seconds}.
 *
 * <p>Arguments: {@code host port realm max-seconds}.</p>
 */
public final class KdcRelayRolloutProbe {

    private KdcRelayRolloutProbe() {
    }

    public static void main(String[] args) throws Exception {
        String host = args[0];
        int port = Integer.parseInt(args[1]);
        String realm = args[2];
        long until = System.nanoTime() + Duration.ofSeconds(Long.parseLong(args[3])).toNanos();
        TcpManagedKdcRelayAdapter relay = new TcpManagedKdcRelayAdapter(Duration.ofSeconds(3), Duration.ofSeconds(10), 64);
        Path stop = Path.of("/tmp/stop");

        // Warm-up: a new pod is admitted by the NetworkPolicy after a few seconds (k3s) — wait for a first answer.
        long warm = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (true) {
            try {
                relay.exchange(host, port, asReq(realm)).block(Duration.ofSeconds(15));
                break;
            } catch (RuntimeException e) {
                if (System.nanoTime() > warm) {
                    System.out.println("PROBE NEVER_READY " + e.getMessage());
                    System.exit(2);
                }
                Thread.sleep(1_000);
            }
        }
        System.out.println("PROBE READY " + System.currentTimeMillis());
        System.out.flush();

        int rawOk = 0;
        int rawKo = 0;
        int relayOk = 0;
        int relayKo = 0;
        while (System.nanoTime() < until && !Files.exists(stop)) {
            byte[] request = asReq(realm);
            try {
                raw(host, port, request);
                rawOk++;
            } catch (Exception e) {
                rawKo++;
                System.out.println("PROBE RAW_KO " + System.currentTimeMillis() + " " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
            try {
                relay.exchange(host, port, request).block(Duration.ofSeconds(15));
                relayOk++;
            } catch (RuntimeException e) {
                relayKo++;
                System.out.println("PROBE RELAY_KO " + System.currentTimeMillis() + " " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
            System.out.flush();
            Thread.sleep(100);
        }
        System.out.println("PROBE SUMMARY end=" + System.currentTimeMillis() + " raw_ok=" + rawOk + " raw_ko=" + rawKo
                + " relay_ok=" + relayOk + " relay_ko=" + relayKo);
        System.out.flush();
        System.exit(0);
    }

    /** ONE attempt, as the relay did before 2026-11-26: connect (3 s), write, read the length then the reply (10 s in all). */
    private static void raw(String host, int port, byte[] framed) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        try (Socket socket = new Socket()) {
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(host, port), 3_000);
            OutputStream out = socket.getOutputStream();
            out.write(framed);
            out.flush();
            InputStream in = socket.getInputStream();
            byte[] prefix = read(socket, in, 4, deadline);
            int length = ((prefix[0] & 0x7f) << 24) | ((prefix[1] & 0xff) << 16) | ((prefix[2] & 0xff) << 8) | (prefix[3] & 0xff);
            if (length <= 0 || length > 65_536) {
                throw new IllegalStateException("reply of " + length + " octets");
            }
            read(socket, in, length, deadline);
        }
    }

    private static byte[] read(Socket socket, InputStream in, int length, long deadline) throws Exception {
        byte[] buffer = new byte[length];
        int read = 0;
        while (read < length) {
            long left = (deadline - System.nanoTime()) / 1_000_000L;
            if (left <= 0) {
                throw new java.net.SocketTimeoutException("deadline");
            }
            socket.setSoTimeout((int) left);
            int n = in.read(buffer, read, length - read);
            if (n < 0) {
                throw new java.io.EOFException("connection closed by the KDC");
            }
            read += n;
        }
        return buffer;
    }

    // --- an AS-REQ (RFC 4120 §5.4.1) for an UNKNOWN client, no pre-authentication: the KDC answers a KRB-ERROR -------------

    static byte[] asReq(String realm) {
        byte[] body = tlv(0x30, concat(
                ctx(0, tlv(0x03, new byte[]{0x00, 0x50, 0x00, 0x00, 0x00})),
                ctx(1, principalName(1, "relais-sonde")),
                ctx(2, string(realm)),
                ctx(3, principalName(2, "krbtgt", realm)),
                ctx(5, tlv(0x18, ZonedDateTime.now(ZoneOffset.UTC).plusHours(1)
                        .format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss'Z'")).getBytes(StandardCharsets.US_ASCII))),
                ctx(7, integer(new SecureRandom().nextInt(Integer.MAX_VALUE))),
                ctx(8, tlv(0x30, concat(integer(18), integer(17))))));
        byte[] message = tlv(0x6a, tlv(0x30, concat(ctx(1, integer(5)), ctx(2, integer(10)), ctx(4, body))));
        byte[] framed = new byte[message.length + 4];
        framed[0] = (byte) (message.length >>> 24);
        framed[1] = (byte) (message.length >>> 16);
        framed[2] = (byte) (message.length >>> 8);
        framed[3] = (byte) message.length;
        System.arraycopy(message, 0, framed, 4, message.length);
        return framed;
    }

    private static byte[] principalName(int type, String... parts) {
        byte[][] strings = new byte[parts.length][];
        for (int i = 0; i < parts.length; i++) {
            strings[i] = string(parts[i]);
        }
        return tlv(0x30, concat(ctx(0, integer(type)), ctx(1, tlv(0x30, concat(strings)))));
    }

    private static byte[] string(String value) {
        return tlv(0x1b, value.getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] integer(int value) {
        return tlv(0x02, java.math.BigInteger.valueOf(value).toByteArray());
    }

    private static byte[] ctx(int n, byte[] content) {
        return tlv(0xa0 + n, content);
    }

    private static byte[] tlv(int tag, byte[] content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        int n = content.length;
        if (n < 0x80) {
            out.write(n);
        } else if (n < 0x100) {
            out.write(0x81);
            out.write(n);
        } else {
            out.write(0x82);
            out.write(n >>> 8);
            out.write(n & 0xff);
        }
        out.writeBytes(content);
        return out.toByteArray();
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }
}
