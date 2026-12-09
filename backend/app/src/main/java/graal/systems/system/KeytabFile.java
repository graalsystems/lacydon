package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * What a MIT keytab (format {@code 0x0502}, the one of {@code ktutil}, {@code kadmin}, {@code ktpass} and Samba) says of
 * its principals: their names, key version numbers and encryption types — ADR 0114, lot K2, read when an identity of the
 * source {@code keytab} is written.
 *
 * <p><b>Never the keys.</b> The key blocks are skipped, never copied; nothing here is ever logged, and every refusal is a
 * FIXED text ({@link InvalidKeytabException}): no byte, no name read from the file goes into a message or a log.</p>
 *
 * <p>Bounded: at most {@value #MAX_BYTES} bytes, {@value #MAX_ENTRIES} entries, {@value #MAX_COMPONENTS} components. A
 * format {@code 0x0501} keytab (host byte order, from before MIT 1.0) is refused: no tool of the last twenty years writes
 * one.</p>
 */
public final class KeytabFile {

    public static final int MAX_BYTES = 64 * 1024;
    static final int MAX_ENTRIES = 1024;
    static final int MAX_COMPONENTS = 8;
    static final int VERSION = 0x0502;

    /** The AES encryption types (RFC 3962, RFC 8009) — the only ones a realm of graal accepts. */
    public static final Set<Integer> AES = Set.of(17, 18, 19, 20);

    /** IANA Kerberos encryption type numbers → the names of {@code krb5.conf}. */
    static final Map<Integer, String> NAMES = Map.ofEntries(
            Map.entry(1, "des-cbc-crc"), Map.entry(2, "des-cbc-md4"), Map.entry(3, "des-cbc-md5"),
            Map.entry(16, "des3-cbc-sha1"),
            Map.entry(17, "aes128-cts-hmac-sha1-96"), Map.entry(18, "aes256-cts-hmac-sha1-96"),
            Map.entry(19, "aes128-cts-hmac-sha256-128"), Map.entry(20, "aes256-cts-hmac-sha384-192"),
            Map.entry(23, "arcfour-hmac"), Map.entry(24, "arcfour-hmac-exp"),
            Map.entry(25, "camellia128-cts-cmac"), Map.entry(26, "camellia256-cts-cmac"));
    /** The order in which {@link Observed#enctypes()} lists them: strongest first. */
    private static final List<Integer> PREFERENCE = List.of(20, 18, 19, 17, 26, 25, 16, 23, 24, 3, 2, 1);

    /** A refusal with a FIXED text: never a byte or a name of the file. */
    public static final class InvalidKeytabException extends RuntimeException {
        public InvalidKeytabException(String reason) {
            super(reason, null, false, false);
        }
    }

    /** One key of the keytab, without the key. */
    public record Entry(String principal, int kvno, int enctype) {
        public String enctypeName() {
            return name(this.enctype);
        }
    }

    /**
     * What the keytab holds for ONE principal: its highest kvno, the encryption types of its keys at that kvno (strongest
     * first), and whether one of them is AES.
     */
    public record Observed(int kvno, List<String> enctypes, boolean aes) {
    }

    private final List<Entry> entries;

    private KeytabFile(List<Entry> entries) {
        this.entries = List.copyOf(entries);
    }

    public List<Entry> entries() {
        return this.entries;
    }

    public static String name(int enctype) {
        return NAMES.getOrDefault(enctype, "enctype-" + enctype);
    }

    /** Parses the bytes of a keytab; {@link InvalidKeytabException} with a fixed text otherwise. */
    public static KeytabFile parse(byte[] bytes) {
        if (bytes == null || bytes.length < 2) {
            throw new InvalidKeytabException("the secret is not a keytab (too short)");
        }
        if (bytes.length > MAX_BYTES) {
            throw new InvalidKeytabException("the keytab is larger than " + MAX_BYTES + " bytes");
        }
        ByteBuffer in = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        int version = in.getShort() & 0xffff;
        if (version == 0x0501) {
            throw new InvalidKeytabException("the keytab is in the format 0x0501 (host byte order): only the MIT format 0x0502 is read");
        }
        if (version != VERSION) {
            throw new InvalidKeytabException("the secret is not a MIT keytab (format 0x0502)");
        }
        List<Entry> entries = new ArrayList<>();
        while (in.remaining() >= 4) {
            int size = in.getInt();
            if (size == 0) {
                break;
            }
            int length = size < 0 ? -size : size;
            if (size == Integer.MIN_VALUE || length > in.remaining()) {
                throw new InvalidKeytabException("the keytab is truncated");
            }
            if (size < 0) {
                // A hole left by a removed entry (ktutil delent): skipped.
                in.position(in.position() + length);
                continue;
            }
            if (entries.size() >= MAX_ENTRIES) {
                throw new InvalidKeytabException("the keytab holds more than " + MAX_ENTRIES + " keys");
            }
            ByteBuffer entry = in.slice(in.position(), length).order(ByteOrder.BIG_ENDIAN);
            in.position(in.position() + length);
            entries.add(entry(entry));
        }
        if (entries.isEmpty()) {
            throw new InvalidKeytabException("the keytab holds no key");
        }
        return new KeytabFile(entries);
    }

    private static Entry entry(ByteBuffer e) {
        try {
            int components = e.getShort() & 0xffff;
            if (components < 1 || components > MAX_COMPONENTS) {
                throw new InvalidKeytabException("a principal of the keytab is malformed");
            }
            String realm = counted(e);
            List<String> names = new ArrayList<>(components);
            for (int i = 0; i < components; i++) {
                names.add(counted(e));
            }
            e.getInt(); // name type
            e.getInt(); // timestamp
            int kvno = e.get() & 0xff;
            int enctype = e.getShort() & 0xffff;
            int keyLength = e.getShort() & 0xffff;
            if (keyLength > e.remaining()) {
                throw new InvalidKeytabException("the keytab is truncated");
            }
            // The key itself: skipped, never read into anything.
            e.position(e.position() + keyLength);
            if (e.remaining() >= 4) {
                // The 32-bit kvno (MIT 1.14+), which wins over the 8-bit one when it is not zero.
                int wide = e.getInt();
                if (wide != 0) {
                    kvno = wide;
                }
            }
            if (realm.isEmpty() || names.stream().anyMatch(String::isEmpty)) {
                throw new InvalidKeytabException("a principal of the keytab is malformed");
            }
            return new Entry(String.join("/", names) + "@" + realm, kvno, enctype);
        } catch (java.nio.BufferUnderflowException | IndexOutOfBoundsException truncated) {
            throw new InvalidKeytabException("the keytab is truncated");
        }
    }

    private static String counted(ByteBuffer e) {
        int length = e.getShort() & 0xffff;
        if (length > e.remaining()) {
            throw new InvalidKeytabException("the keytab is truncated");
        }
        byte[] value = new byte[length];
        e.get(value);
        for (byte b : value) {
            if (b >= 0 && b < 0x20 || b == 0x7f) {
                throw new InvalidKeytabException("a principal of the keytab is malformed");
            }
        }
        return new String(value, StandardCharsets.UTF_8);
    }

    /** The keys of {@code principal} (exact, case included: a Kerberos name is case sensitive), or empty. */
    public Optional<Observed> observe(String principal) {
        List<Entry> mine = this.entries.stream().filter(e -> e.principal().equals(principal)).toList();
        if (mine.isEmpty()) {
            return Optional.empty();
        }
        int kvno = mine.stream().mapToInt(Entry::kvno).max().orElseThrow();
        Set<Integer> types = new LinkedHashSet<>();
        mine.stream().filter(e -> e.kvno() == kvno).map(Entry::enctype)
                .sorted(Comparator.comparingInt(t -> PREFERENCE.contains(t) ? PREFERENCE.indexOf(t) : PREFERENCE.size() + t))
                .forEach(types::add);
        List<String> names = types.stream().map(KeytabFile::name).toList();
        return Optional.of(new Observed(kvno, names, types.stream().anyMatch(AES::contains)));
    }
}
