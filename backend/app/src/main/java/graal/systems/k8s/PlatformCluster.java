package graal.systems.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Is the cluster of a target that of graal-api (2026-10-26)? Same certificate authority as the
 * ServiceAccount of the graal-api pod = same cluster. Used for the workloads that graal-api REACHES through
 * {@code <service>.<namespace>.svc} (workspaces, kernel, endpoints): on another cluster, this name designates the
 * graal-api cluster, and the workload created over there would be reached by nothing (silent 502). With no authority
 * in the kubeconfig (`insecure-skip-tls-verify`), nothing allows us to say so: not the same.
 */
public final class PlatformCluster {

    private PlatformCluster() {
    }

    /** True if a certificate of {@code kubeconfigCaData} (base64 of a PEM) is also in {@code platformCaPem}. */
    public static boolean sameAuthority(String platformCaPem, String kubeconfigCaData) {
        if (platformCaPem == null || platformCaPem.isBlank() || kubeconfigCaData == null || kubeconfigCaData.isBlank()) {
            return false;
        }
        try {
            Set<Certificate> platform = certificates(platformCaPem.getBytes(StandardCharsets.UTF_8));
            Set<Certificate> target = certificates(Base64.getMimeDecoder().decode(kubeconfigCaData.trim()));
            return !platform.isEmpty() && !Collections.disjoint(platform, target);
        } catch (IllegalArgumentException | CertificateException e) {
            return false;
        }
    }

    private static Set<Certificate> certificates(byte[] pem) throws CertificateException {
        Collection<? extends Certificate> certificates = CertificateFactory.getInstance("X.509").generateCertificates(new ByteArrayInputStream(pem));
        return new HashSet<>(certificates);
    }
}
