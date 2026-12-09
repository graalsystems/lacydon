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
 * Le cluster d'une cible est-il celui de graal-api (2026-10-26) ? Même autorité de certification que le
 * ServiceAccount du pod de graal-api = même cluster. Sert aux charges que graal-api JOINT par
 * {@code <service>.<namespace>.svc} (espaces, noyau, endpoints) : sur un autre cluster, ce nom désigne le cluster de
 * graal-api, et la charge créée là-bas ne serait jointe par rien (502 muet). Sans autorité dans le kubeconfig
 * (`insecure-skip-tls-verify`), rien ne permet de le dire : pas le même.
 */
public final class PlatformCluster {

    private PlatformCluster() {
    }

    /** Vrai si un certificat de {@code kubeconfigCaData} (base64 d'un PEM) est aussi dans {@code platformCaPem}. */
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
