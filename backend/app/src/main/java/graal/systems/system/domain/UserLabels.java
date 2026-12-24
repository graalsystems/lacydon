package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.system.StandardErrorCodes;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The labels, affinity and toleration that a user sets in the {@code metadata} of a job, a
 * run or a warehouse, and that the templates copy onto the pods of {@code graal-run}.
 *
 * <p>ADR 0083, lot L0 (2026-10-20): a key that shadows a platform label ({@code tenant_id},
 * {@code run_id}, {@code graal.systems/run-id}...) assigned the pod to another tenant or chose
 * its NetworkPolicy for it, and a value carrying a line break injected YAML. The
 * templates filter and quote ({@code labels.ftl}); here the API refuses with 400 before writing.</p>
 */
final class UserLabels {

    static final List<String> KEYS = List.of("labels", "affinity", "toleration");

    /** The labels the platform sets itself; same list as {@code labels.ftl}. */
    static final Set<String> RESERVED = Set.of("tenant_id", "project_id", "job_id", "run_id", "pod_type",
            "type", "instance_type", "app", "datawarehouse_id");

    private static final Pattern NAME = Pattern.compile("([A-Za-z0-9][-A-Za-z0-9_.]*)?[A-Za-z0-9]");
    private static final Pattern DNS_SUBDOMAIN = Pattern.compile("[a-z0-9]([-a-z0-9]*[a-z0-9])?(\\.[a-z0-9]([-a-z0-9]*[a-z0-9])?)*");

    private UserLabels() {
    }

    /** The refusal of the first invalid label of {@code metadata}, or {@code null}. */
    static InternalException check(Metadata metadata, StandardErrorCodes code) {
        if (metadata == null) {
            return null;
        }
        for (String key : KEYS) {
            Object value = metadata.any().get(key);
            if (value == null) {
                continue;
            }
            if (!(value instanceof Map<?, ?> map)) {
                return code.wrapAsException("metadata." + key + " must be an object");
            }
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String violation = violation(e.getKey(), e.getValue(), "labels".equals(key));
                if (violation != null) {
                    return code.wrapAsException("metadata." + key + ": " + violation);
                }
            }
        }
        return null;
    }

    /** {@link #check} as a {@code Mono}, evaluated on subscription. */
    static Mono<Void> verify(Metadata metadata, StandardErrorCodes code) {
        return Mono.defer(() -> {
            InternalException refusal = check(metadata, code);
            return refusal == null ? Mono.empty() : Mono.error(refusal);
        });
    }

    /**
     * Only {@code labels} are reserved: a {@code nodeSelector} or a toleration on
     * {@code graal.systems/pool} or {@code kubernetes.io/hostname} is an intended placement, not an impersonation.
     */
    private static String violation(Object rawKey, Object value, boolean label) {
        if (!(rawKey instanceof String key) || !validKey(key)) {
            return "invalid key";
        }
        if (label && reserved(key)) {
            return "key '" + key + "' is reserved";
        }
        if (value instanceof Number || value instanceof Boolean) {
            return null;
        }
        if (!(value instanceof String text) || !(text.isEmpty() || (text.length() <= 63 && NAME.matcher(text).matches()))) {
            return "invalid value for key '" + key + "'";
        }
        return null;
    }

    static boolean reserved(String key) {
        String k = key.toLowerCase(Locale.ROOT);
        return RESERVED.contains(k) || k.startsWith("graal.systems/") || k.contains("kubernetes.io/") || k.contains("k8s.io/");
    }

    static boolean validKey(String key) {
        int slash = key.indexOf('/');
        String name = slash < 0 ? key : key.substring(slash + 1);
        if (slash >= 0) {
            String prefix = key.substring(0, slash);
            if (prefix.isEmpty() || prefix.length() > 253 || !DNS_SUBDOMAIN.matcher(prefix).matches()) {
                return false;
            }
        }
        return !name.isEmpty() && name.length() <= 63 && NAME.matcher(name).matches();
    }
}
