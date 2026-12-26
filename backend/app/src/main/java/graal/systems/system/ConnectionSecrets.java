package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * The value of a secret that the PLATFORM opens for a connection is the base64 of its content. A value that is
 * not is refused (400 {@code CONNECTION_SECRET}), never guessed: the refusal names the secret, never its value.
 */
public final class ConnectionSecrets {

    private ConnectionSecrets() {
    }

    /** The content of a text secret (password, token, client secret, key). */
    public static String text(String secretId, String data) {
        return new String(bytes(secretId, data), StandardCharsets.UTF_8);
    }

    /** A BINARY secret (keytab), which stays in base64: checked, then returned as stored. */
    public static String binary(String secretId, String data) {
        java.util.Arrays.fill(bytes(secretId, data.replaceAll("\\s", "")), (byte) 0);
        return data;
    }

    private static byte[] bytes(String secretId, String data) {
        try {
            return Base64.getDecoder().decode(data);
        } catch (IllegalArgumentException e) {
            // The cause is not chained: its message quotes a character of the value.
            throw StandardErrorCodes.CONNECTION_SECRET.wrapAsException("The value of secret " + secretId
                    + " is not base64, so the platform cannot open it: replace its value in the console, which encodes it,"
                    + " or write it in base64 through the API (the data of the secret)");
        }
    }
}
