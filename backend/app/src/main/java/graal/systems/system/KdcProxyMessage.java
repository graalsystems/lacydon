package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.regex.Pattern;

/**
 * The envelope of the HTTPS KDC proxy (MS-KKDCP §2.2.2, lot KG2c, ADR 0114 addendum point 5): graal-api decodes THIS DER
 * structure and nothing else — the Kerberos message it carries stays opaque bytes, never parsed, except its FIRST octet
 * (revue du relais, 2026-11-27): {@code 0x6a} (AS-REQ, [APPLICATION 10]) or {@code 0x6c} (TGS-REQ, [APPLICATION 12]) only.
 * krb5kdc (MIT) closes the TCP connection without a reply to any other message, which the relay would take for a
 * transport failure and try again ({@code TcpManagedKdcRelayAdapter}): two connections to the KDC per request, at will.
 * Checked here, with the envelope, so before any lookup of the {@code proxyId} (KG2c's order without an oracle).
 * Revue de DK1 (2026-12-06, ADR 0114 « un proxyId par utilisateur ») : of an AS-REQ, its {@code cname} and {@code realm} are
 * read too ({@link Request#asReqClient()}), AFTER the lookup and never as a 400 — the relay sends an AS-REQ only for the
 * user of the {@code proxyId}; anything it cannot read is the uniform 404. Second review of DK1 (2026-12-07): the types of
 * its {@code padata} too — an AS-REQ armored by FAST ({@code PA-FX-FAST}, type {@value #PA_FX_FAST}) is read as « no
 * client »: MIT replaces the outer request by the inner, ENCRYPTED one (RFC 6113 §5.4.2), whose {@code cname} graal cannot
 * read, so the outer {@code cname} proves nothing.
 *
 * <pre>
 * KDC-PROXY-MESSAGE ::= SEQUENCE {
 *     kerb-message   [0] OCTET STRING,       -- the Kerberos message WITH its 4-octet TCP length (RFC 4120 §7.2.2)
 *     target-domain  [1] KERB-REALM OPTIONAL, -- GeneralString
 *     dclocator-hint [2] INTEGER OPTIONAL      -- ignored
 * }
 * </pre>
 *
 * <p>Strict DER only (explicit tags in this order, definite and minimal lengths, nothing after the sequence, no other
 * field): anything else is {@link Invalid}, whose message names the defect, never a byte of the input. The TCP length of
 * {@code kerb-message} must be exactly what follows it, its high bit clear (no extension).</p>
 */
public final class KdcProxyMessage {

    /** The longest body read (ADR 0114 addendum: 32 KiB). */
    public static final int MAX_REQUEST = 32 * 1024;
    /** The longest Kerberos reply relayed (an AS-REP of PKINIT carries the KDC's certificate: a few KiB). */
    public static final int MAX_REPLY = 64 * 1024;
    private static final Pattern REALM = Pattern.compile("^[A-Z0-9][A-Z0-9.-]{0,62}$");

    private static final int SEQUENCE = 0x30;
    private static final int OCTET_STRING = 0x04;
    private static final int GENERAL_STRING = 0x1B;
    private static final int INTEGER = 0x02;
    /** AS-REQ ::= [APPLICATION 10] (RFC 4120 §5.4.1), its identifier octet. */
    static final int AS_REQ = 0x6A;
    /** TGS-REQ ::= [APPLICATION 12] (RFC 4120 §5.4.1), its identifier octet. */
    static final int TGS_REQ = 0x6C;
    /** {@code PA-FX-FAST} (RFC 6113 §5.4.2): the request carries an armored inner request. */
    static final int PA_FX_FAST = 136;

    private KdcProxyMessage() {
    }

    /** A request that cannot be relayed: 400 by name, nothing looked up. */
    public static final class Invalid extends RuntimeException {
        public Invalid(String message) {
            super(message, null, false, false);
        }
    }

    /**
     * A decoded request: {@code framed} is {@code kerb-message} as received (length prefix included, sent as is to the
     * KDC over TCP), {@code targetDomain} the realm the client asks for (never null: a request without one is refused).
     */
    public record Request(byte[] framed, String targetDomain) {

        /** An AS-REQ ([APPLICATION 10]); otherwise a TGS-REQ, the only other message {@link #decode} admits. */
        public boolean asReq() {
            return this.framed.length > 4 && (this.framed[4] & 0xFF) == AS_REQ;
        }

        /**
         * The client an AS-REQ names (revue de DK1, 2026-12-06): {@code req-body.cname} and {@code req-body.realm}, read in
         * the DER and nothing else of the Kerberos message (RFC 4120 §5.4.1) but the TYPES of its {@code padata}. Empty for a
         * TGS-REQ, for an AS-REQ without {@code cname} or that this strict reading cannot follow, and for an AS-REQ whose
         * {@code padata} holds {@code PA-FX-FAST} (136, second review of DK1, 2026-12-07: the KDC would serve the client of
         * the encrypted inner request, not this {@code cname}) — the relay then refuses it like an unknown {@code proxyId}
         * (one 404 for all), never with a 400 that would depend on the {@code proxyId}.
         */
        public java.util.Optional<ClientName> asReqClient() {
            if (!asReq()) {
                return java.util.Optional.empty();
            }
            try {
                Reader top = new Reader(this.framed, 4, this.framed.length);
                Reader request = top.single(AS_REQ, "AS-REQ").single(SEQUENCE, "KDC-REQ is not a SEQUENCE");
                request.expect(0xA1, "pvno [1]");
                request.expect(0xA2, "msg-type [2]");
                if (request.hasMore() && request.peek() == 0xA3) {
                    Reader padata = request.expect(0xA3, "padata [3]").single(SEQUENCE, "padata is not a SEQUENCE OF");
                    while (padata.hasMore()) {
                        // PA-DATA ::= SEQUENCE { padata-type [1] Int32, padata-value [2] OCTET STRING }
                        Reader entry = padata.expect(SEQUENCE, "PA-DATA is not a SEQUENCE");
                        byte[] type = entry.expect(0xA1, "padata-type [1]").single(INTEGER, "padata-type is not an INTEGER").rest();
                        if (type.length == 0 || type.length > 4) {
                            return java.util.Optional.empty();
                        }
                        int value = type[0];
                        for (int i = 1; i < type.length; i++) {
                            value = (value << 8) | (type[i] & 0xFF);
                        }
                        if (value == PA_FX_FAST) {
                            return java.util.Optional.empty();
                        }
                    }
                }
                Reader body = request.single(0xA4, "req-body [4]").single(SEQUENCE, "KDC-REQ-BODY is not a SEQUENCE");
                body.expect(0xA0, "kdc-options [0]");
                if (!body.hasMore() || body.peek() != 0xA1) {
                    return java.util.Optional.empty();
                }
                Reader name = body.expect(0xA1, "cname [1]").single(SEQUENCE, "PrincipalName is not a SEQUENCE");
                name.expect(0xA0, "name-type [0]");
                Reader strings = name.single(0xA1, "name-string [1]").single(SEQUENCE, "name-string is not a SEQUENCE");
                java.util.List<String> components = new java.util.ArrayList<>();
                while (strings.hasMore()) {
                    components.add(new String(strings.expect(GENERAL_STRING, "KerberosString").rest(), StandardCharsets.UTF_8));
                }
                String realm = new String(body.expect(0xA2, "realm [2]").single(GENERAL_STRING, "Realm").rest(), StandardCharsets.US_ASCII);
                return java.util.Optional.of(new ClientName(java.util.List.copyOf(components), realm));
            } catch (Invalid | ArrayIndexOutOfBoundsException e) {
                return java.util.Optional.empty();
            }
        }

        @Override
        public String toString() {
            return "KdcProxyMessage.Request[" + this.framed.length + " bytes, " + this.targetDomain + "]";
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Request r && Arrays.equals(this.framed, r.framed) && this.targetDomain.equals(r.targetDomain);
        }

        @Override
        public int hashCode() {
            return 31 * Arrays.hashCode(this.framed) + this.targetDomain.hashCode();
        }
    }

    /** The client an AS-REQ names: the components of its {@code cname} and its realm. */
    public record ClientName(java.util.List<String> components, String realm) {

        /** Exactly the one-component principal {@code name@realm}. */
        public boolean is(String name, String expectedRealm) {
            return this.components.size() == 1 && this.components.getFirst().equals(name) && this.realm.equals(expectedRealm);
        }
    }

    /** The DER of a request, strictly. */
    public static Request decode(byte[] der) {
        if (der == null || der.length == 0) {
            throw new Invalid("empty body");
        }
        if (der.length > MAX_REQUEST) {
            throw new Invalid("body longer than " + MAX_REQUEST + " bytes");
        }
        Reader top = new Reader(der, 0, der.length);
        Reader sequence = top.expect(SEQUENCE, "KDC-PROXY-MESSAGE is not a SEQUENCE");
        if (top.hasMore()) {
            throw new Invalid("bytes after the KDC-PROXY-MESSAGE");
        }
        if (!sequence.hasMore() || sequence.peek() != 0xA0) {
            throw new Invalid("kerb-message [0] is missing");
        }
        Reader message = sequence.expect(0xA0, "kerb-message [0] is missing").single(OCTET_STRING, "kerb-message is not an OCTET STRING");
        byte[] framed = message.rest();
        checkFraming(framed, MAX_REQUEST, "kerb-message");
        int type = framed[4] & 0xFF;
        if (type != AS_REQ && type != TGS_REQ) {
            throw new Invalid("kerb-message is neither an AS-REQ [APPLICATION 10] nor a TGS-REQ [APPLICATION 12]");
        }
        String realm = null;
        if (sequence.hasMore() && sequence.peek() == 0xA1) {
            byte[] value = sequence.expect(0xA1, "target-domain").single(GENERAL_STRING, "target-domain is not a GeneralString").rest();
            realm = new String(value, StandardCharsets.US_ASCII);
            if (!REALM.matcher(realm).matches()) {
                throw new Invalid("target-domain is not a realm of graal (^[A-Z0-9][A-Z0-9.-]{0,62}$)");
            }
        }
        if (sequence.hasMore() && sequence.peek() == 0xA2) {
            byte[] hint = sequence.expect(0xA2, "dclocator-hint").single(INTEGER, "dclocator-hint is not an INTEGER").rest();
            if (hint.length == 0 || hint.length > 8
                    || (hint.length > 1 && ((hint[0] == 0 && (hint[1] & 0x80) == 0) || (hint[0] == (byte) 0xFF && (hint[1] & 0x80) != 0)))) {
                throw new Invalid("dclocator-hint is not a DER INTEGER");
            }
        }
        if (sequence.hasMore()) {
            throw new Invalid("unexpected field in KDC-PROXY-MESSAGE");
        }
        if (realm == null) {
            throw new Invalid("target-domain is required");
        }
        return new Request(framed, realm);
    }

    /**
     * A Kerberos message over TCP (RFC 4120 §7.2.2): 4 octets of length, high bit clear, then exactly that many octets
     * (at least one), {@code max} in all.
     */
    public static void checkFraming(byte[] framed, int max, String what) {
        if (framed.length < 5) {
            throw new Invalid(what + " is shorter than its TCP length");
        }
        if (framed.length > max) {
            throw new Invalid(what + " is longer than " + max + " bytes");
        }
        if ((framed[0] & 0x80) != 0) {
            throw new Invalid(what + ": TCP length with the reserved high bit set");
        }
        long length = tcpLength(framed);
        if (length != framed.length - 4L) {
            throw new Invalid(what + ": TCP length " + length + " does not match the " + (framed.length - 4) + " bytes that follow");
        }
    }

    /** The 4-octet big-endian length that starts a Kerberos message over TCP. */
    public static long tcpLength(byte[] prefix) {
        return ((prefix[0] & 0xFFL) << 24) | ((prefix[1] & 0xFFL) << 16) | ((prefix[2] & 0xFFL) << 8) | (prefix[3] & 0xFFL);
    }

    /** The DER of the reply: {@code KDC-PROXY-MESSAGE} with {@code kerb-message} only (what MIT and Windows send back). */
    public static byte[] encodeReply(byte[] framedReply) {
        checkFraming(framedReply, MAX_REPLY, "the KDC reply");
        byte[] octets = tlv(OCTET_STRING, framedReply);
        return tlv(SEQUENCE, tlv(0xA0, octets));
    }

    /** The DER of a request (for the tests and a client of graal): {@code kerb-message} and {@code target-domain}. */
    public static byte[] encodeRequest(byte[] framed, String targetDomain) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes(tlv(0xA0, tlv(OCTET_STRING, framed)));
        if (targetDomain != null) {
            body.writeBytes(tlv(0xA1, tlv(GENERAL_STRING, targetDomain.getBytes(StandardCharsets.US_ASCII))));
        }
        return tlv(SEQUENCE, body.toByteArray());
    }

    /**
     * A minimal AS-REQ without pre-authentication for {@code name@realm} (krbtgt of the realm, AES only), framed for TCP —
     * what {@code kinit} sends first. For the tests and the benches: a KDC answers it with KRB-ERROR 25
     * (PREAUTH_REQUIRED) when the principal exists, 6 (C_PRINCIPAL_UNKNOWN) otherwise.
     */
    public static byte[] encodeAsReq(String name, String realm) {
        return encodeAsReq(name, realm, new int[0]);
    }

    /**
     * The same AS-REQ with a {@code padata} of these types, each with an empty value (for the tests: {@value #PA_FX_FAST}
     * for an AS-REQ armored by FAST).
     */
    public static byte[] encodeAsReq(String name, String realm, int... padataTypes) {
        byte[] realmBytes = realm.getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes(tlv(0xA0, tlv(0x03, new byte[]{0, 0x40, (byte) 0x81, 0, 0x10})));
        body.writeBytes(tlv(0xA1, principalName(1, name)));
        body.writeBytes(tlv(0xA2, tlv(GENERAL_STRING, realmBytes)));
        body.writeBytes(tlv(0xA3, principalName(2, "krbtgt", realm)));
        body.writeBytes(tlv(0xA5, tlv(0x18, "20370913024805Z".getBytes(StandardCharsets.US_ASCII))));
        body.writeBytes(tlv(0xA7, tlv(INTEGER, new byte[]{0x1F, 0x2E, 0x3D, 0x4C})));
        body.writeBytes(tlv(0xA8, tlv(SEQUENCE, concat(tlv(INTEGER, new byte[]{18}), tlv(INTEGER, new byte[]{17})))));
        ByteArrayOutputStream request = new ByteArrayOutputStream();
        request.writeBytes(tlv(0xA1, tlv(INTEGER, new byte[]{5})));
        request.writeBytes(tlv(0xA2, tlv(INTEGER, new byte[]{10})));
        if (padataTypes.length > 0) {
            ByteArrayOutputStream padata = new ByteArrayOutputStream();
            for (int type : padataTypes) {
                byte[] value = java.math.BigInteger.valueOf(type).toByteArray();
                padata.writeBytes(tlv(SEQUENCE, concat(tlv(0xA1, tlv(INTEGER, value)), tlv(0xA2, tlv(OCTET_STRING, new byte[0])))));
            }
            request.writeBytes(tlv(0xA3, tlv(SEQUENCE, padata.toByteArray())));
        }
        request.writeBytes(tlv(0xA4, tlv(SEQUENCE, body.toByteArray())));
        return frame(tlv(AS_REQ, tlv(SEQUENCE, request.toByteArray())));
    }

    private static byte[] principalName(int type, String... components) {
        ByteArrayOutputStream strings = new ByteArrayOutputStream();
        for (String component : components) {
            strings.writeBytes(tlv(GENERAL_STRING, component.getBytes(StandardCharsets.UTF_8)));
        }
        return tlv(SEQUENCE, concat(tlv(0xA0, tlv(INTEGER, new byte[]{(byte) type})), tlv(0xA1, tlv(SEQUENCE, strings.toByteArray()))));
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    /** {@code kerb-message} of a reply ({@link #encodeReply}'s inverse, strict). */
    public static byte[] decodeReply(byte[] der) {
        Reader top = new Reader(der, 0, der.length);
        Reader sequence = top.expect(SEQUENCE, "not a SEQUENCE");
        if (top.hasMore()) {
            throw new Invalid("bytes after the KDC-PROXY-MESSAGE");
        }
        byte[] framed = sequence.expect(0xA0, "kerb-message [0] is missing").single(OCTET_STRING, "not an OCTET STRING").rest();
        checkFraming(framed, MAX_REPLY, "kerb-message");
        return framed;
    }

    /** {@code value} prefixed by its 4-octet TCP length. */
    public static byte[] frame(byte[] value) {
        byte[] framed = new byte[value.length + 4];
        framed[0] = (byte) (value.length >>> 24);
        framed[1] = (byte) (value.length >>> 16);
        framed[2] = (byte) (value.length >>> 8);
        framed[3] = (byte) value.length;
        System.arraycopy(value, 0, framed, 4, value.length);
        return framed;
    }

    static byte[] tlv(int tag, byte[] value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(value.length + 6);
        out.write(tag);
        int length = value.length;
        if (length < 0x80) {
            out.write(length);
        } else if (length <= 0xFF) {
            out.write(0x81);
            out.write(length);
        } else if (length <= 0xFFFF) {
            out.write(0x82);
            out.write(length >>> 8);
            out.write(length & 0xFF);
        } else {
            out.write(0x83);
            out.write(length >>> 16);
            out.write((length >>> 8) & 0xFF);
            out.write(length & 0xFF);
        }
        out.writeBytes(value);
        return out.toByteArray();
    }

    /** A window of DER bytes, read element by element. */
    private static final class Reader {
        private final byte[] bytes;
        private int position;
        private final int end;

        Reader(byte[] bytes, int position, int end) {
            this.bytes = bytes;
            this.position = position;
            this.end = end;
        }

        boolean hasMore() {
            return this.position < this.end;
        }

        int peek() {
            return this.bytes[this.position] & 0xFF;
        }

        /** The content of the next element, which must carry {@code tag}. */
        Reader expect(int tag, String missing) {
            if (!hasMore() || peek() != tag) {
                throw new Invalid(missing);
            }
            this.position++;
            int length = length();
            Reader content = new Reader(this.bytes, this.position, this.position + length);
            this.position += length;
            return content;
        }

        /** The content of the ONLY element of this window, which must carry {@code tag}. */
        Reader single(int tag, String wrong) {
            Reader content = expect(tag, wrong);
            if (hasMore()) {
                throw new Invalid(wrong + " (more than one element in its tag)");
            }
            return content;
        }

        byte[] rest() {
            byte[] copy = Arrays.copyOfRange(this.bytes, this.position, this.end);
            this.position = this.end;
            return copy;
        }

        /** A DER length: definite, minimal, at most 3 octets of length, within the window. */
        private int length() {
            if (!hasMore()) {
                throw new Invalid("truncated DER length");
            }
            int first = this.bytes[this.position++] & 0xFF;
            int length;
            if (first < 0x80) {
                length = first;
            } else if (first == 0x80) {
                throw new Invalid("indefinite DER length");
            } else {
                int octets = first & 0x7F;
                if (octets > 3) {
                    throw new Invalid("DER length too long");
                }
                if (this.end - this.position < octets) {
                    throw new Invalid("truncated DER length");
                }
                if ((this.bytes[this.position] & 0xFF) == 0) {
                    throw new Invalid("DER length not minimal");
                }
                length = 0;
                for (int i = 0; i < octets; i++) {
                    length = (length << 8) | (this.bytes[this.position++] & 0xFF);
                }
                if (length < 0x80) {
                    throw new Invalid("DER length not minimal");
                }
            }
            if (length > this.end - this.position) {
                throw new Invalid("DER length beyond the end of the body");
            }
            return length;
        }
    }
}
