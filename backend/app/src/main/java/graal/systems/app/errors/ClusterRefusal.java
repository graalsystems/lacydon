package graal.systems.app.errors;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Error;
import graal.systems.core.SharedErrorCodes;
import io.fabric8.kubernetes.client.KubernetesClientException;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the CLUSTER of an infrastructure refuses is not an internal error (2026-12-25): explicit 400
 * {@code INFRASTRUCTURE_CONFIGURATION_ERROR}, not a 500 {@code UNKNOWN}. Measured on an infrastructure whose namespace had
 * been prepared by hand: a stopped SQL engine could not be started again ({@code patch secrets} missing), and the person
 * only read "Unknown error".
 *
 * <p>Read from the cause chain, for the two answers of an apiserver that a retry does not change: 401 (credentials) and
 * 403 (missing right, quota, admission rule). A missing right is NAMED, because somebody has to grant it. The rest of what the
 * cluster says stays in the log: it names service accounts, webhooks and images that a member has no business reading.</p>
 */
public final class ClusterRefusal {

    /** {@code … cannot patch resource "secrets" in API group "" in the namespace "runs"}: the RBAC sentence of Kubernetes. */
    private static final Pattern MISSING_RIGHT = Pattern.compile(
            "cannot ([a-z]+) resource \"([a-z0-9./-]+)\"(?: in API group \"([a-z0-9.-]*)\")?(?: in the namespace \"([a-z0-9-]+)\")?");

    /** {@code error} for the caller, {@code detail} for the log. */
    public record Verdict(Error error, String detail) {
    }

    private ClusterRefusal() {
    }

    public static Optional<Verdict> of(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof KubernetesClientException refusal && (refusal.getCode() == 401 || refusal.getCode() == 403)) {
                return Optional.of(new Verdict(SharedErrorCodes.INFRASTRUCTURE_CONFIGURATION_ERROR.getError(sentence(refusal)),
                        String.valueOf(refusal.getMessage())));
            }
        }
        return Optional.empty();
    }

    private static String sentence(KubernetesClientException refusal) {
        if (refusal.getCode() == 401) {
            return "its cluster does not accept the credentials of the platform";
        }
        String said = String.valueOf(refusal.getMessage());
        Matcher right = MISSING_RIGHT.matcher(said);
        if (right.find()) {
            String group = right.group(3) == null || right.group(3).isEmpty() ? "" : "." + right.group(3);
            String namespace = right.group(4) == null ? "" : " in the namespace " + right.group(4);
            return "the platform may not " + right.group(1) + " " + right.group(2) + group + namespace
                    + " of its cluster (POST /infrastructures/{id}/check lists the rights that are missing)";
        }
        return said.contains("exceeded quota") ? "the quota of the namespace on its cluster is reached"
                : "its cluster refused the request (a rule of the cluster, not a missing right)";
    }
}
