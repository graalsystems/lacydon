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
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;

/**
 * Des keytabs MIT (format 0x0502) de test, écrites octet par octet comme {@code ktutil} : clés ALÉATOIRES (jamais une vraie
 * clé), un principal, un kvno, des types de chiffrement au choix (RC4 compris, pour prouver le refus).
 */
public final class TestKeytabs {

    public static final int AES256 = 18;
    public static final int AES128 = 17;
    public static final int RC4 = 23;
    public static final int DES_CBC_MD5 = 3;

    private static final SecureRandom RANDOM = new SecureRandom();

    /** One key: principal {@code name[/instance]@REALM}, its kvno, its encryption type. */
    public record Key(String principal, int kvno, int enctype) {
    }

    public static byte[] of(Key... keys) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            DataOutputStream data = new DataOutputStream(out);
            data.writeShort(0x0502);
            for (Key key : keys) {
                byte[] entry = entry(key, true);
                data.writeInt(entry.length);
                data.write(entry);
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The base64 value of a platform secret that holds the keytab. */
    public static String base64(Key... keys) {
        return Base64.getEncoder().encodeToString(of(keys));
    }

    /** An entry, with ({@code wide}) or without the trailing 32-bit kvno. */
    static byte[] entry(Key key, boolean wide) throws IOException {
        int at = key.principal().lastIndexOf('@');
        String realm = key.principal().substring(at + 1);
        List<String> components = List.of(key.principal().substring(0, at).split("/"));
        ByteArrayOutputStream entry = new ByteArrayOutputStream();
        DataOutputStream e = new DataOutputStream(entry);
        e.writeShort(components.size());
        counted(e, realm.getBytes(StandardCharsets.UTF_8));
        for (String c : components) {
            counted(e, c.getBytes(StandardCharsets.UTF_8));
        }
        e.writeInt(1); // KRB5_NT_PRINCIPAL
        e.writeInt(0);
        e.writeByte(key.kvno() & 0xff);
        e.writeShort(key.enctype());
        byte[] k = new byte[key.enctype() == AES256 ? 32 : 16];
        RANDOM.nextBytes(k);
        counted(e, k);
        if (wide) {
            e.writeInt(key.kvno());
        }
        e.flush();
        return entry.toByteArray();
    }

    private static void counted(DataOutputStream out, byte[] bytes) throws IOException {
        out.writeShort(bytes.length);
        out.write(bytes);
    }

    private TestKeytabs() {
    }
}
