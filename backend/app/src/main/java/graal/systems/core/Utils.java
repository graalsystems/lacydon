package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

public abstract class Utils {

    /**
     * The name of the Kubernetes resources of a workspace (Deployment, Service): {@code ws-<sig40>},
     * 43 characters. A Service name must be a DNS-1035 label (start with a LETTER); the old
     * {@code <sig40>-workspace} started with a digit in 10 cases out of 16 — POST /workspaces as a 500,
     * 422 from the apiserver (graal-20, k3d, 2026-10-03).
     */
    public static String workspaceResourceName(String workspaceId) {
        return "ws-" + sig40(workspaceId);
    }

    public static String sig40(String jobId, String runId) {
        return sig40("job-" + jobId + "-" + runId);
    }

    public static String sig40(String text) {
        MessageDigest messageDigest;
        try {
            messageDigest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
        // Spring Security 7 removed org.springframework.security.crypto.codec.Hex;
        // java.util.HexFormat produces the same lower-case hexadecimal string.
        String s = HexFormat.of().formatHex(messageDigest.digest(text.replace("-", "").getBytes(StandardCharsets.UTF_8)));
        return s.substring(0, Math.min(s.length(), 40));
    }
}
