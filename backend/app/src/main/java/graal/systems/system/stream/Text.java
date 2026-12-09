package graal.systems.system.stream;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.nio.ByteBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/** Octets d'un message vers du TEXTE : UTF-8, caracteres invalides remplaces, coupe a {@code max} octets. */
final class Text {

    private Text() {
    }

    static String of(byte[] bytes, int max) {
        if (bytes == null) {
            return null;
        }
        int length = Math.min(bytes.length, max);
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        // Une coupe au milieu d'un caractere ne doit pas laisser un U+FFFD de plus : on recule a une frontiere.
        if (bytes.length > max) {
            while (length > 0 && (bytes[length] & 0xC0) == 0x80) {
                length--;
            }
        }
        try {
            return decoder.decode(ByteBuffer.wrap(bytes, 0, length)).toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            return new String(bytes, 0, length, StandardCharsets.UTF_8);
        }
    }
}
