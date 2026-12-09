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
     * Le nom des ressources Kubernetes d'un espace de travail (Deployment, Service) : {@code ws-<sig40>},
     * 43 caractères. Un nom de Service doit être un label DNS-1035 (commencer par une LETTRE) ; l'ancien
     * {@code <sig40>-workspace} commençait par un chiffre dans 10 cas sur 16 — POST /workspaces en 500,
     * 422 de l'apiserver (graal-20, k3d, 2026-10-03).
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
        // Spring Security 7 a supprime org.springframework.security.crypto.codec.Hex ;
        // java.util.HexFormat produit la meme chaine hexadecimale en minuscules.
        String s = HexFormat.of().formatHex(messageDigest.digest(text.replace("-", "").getBytes(StandardCharsets.UTF_8)));
        return s.substring(0, Math.min(s.length(), 40));
    }
}
