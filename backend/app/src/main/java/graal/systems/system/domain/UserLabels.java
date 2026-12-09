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
 * Les labels, l'affinité et la tolérance qu'un utilisateur pose dans {@code metadata} d'un job, d'un
 * run ou d'un entrepôt, et que les gabarits recopient sur les pods de {@code graal-run}.
 *
 * <p>ADR 0083, lot L0 (2026-10-20) : une clé homonyme d'un label de la plateforme ({@code tenant_id},
 * {@code run_id}, {@code graal.systems/run-id}...) attribuait le pod à un autre locataire ou lui
 * choisissait sa NetworkPolicy, et une valeur portant un saut de ligne injectait du YAML. Les
 * gabarits filtrent et quotent ({@code labels.ftl}) ; ici l'API refuse en 400 avant d'écrire.</p>
 */
final class UserLabels {

    static final List<String> KEYS = List.of("labels", "affinity", "toleration");

    /** Les labels que la plateforme pose elle-même ; même liste que {@code labels.ftl}. */
    static final Set<String> RESERVED = Set.of("tenant_id", "project_id", "job_id", "run_id", "pod_type",
            "type", "instance_type", "app", "datawarehouse_id");

    private static final Pattern NAME = Pattern.compile("([A-Za-z0-9][-A-Za-z0-9_.]*)?[A-Za-z0-9]");
    private static final Pattern DNS_SUBDOMAIN = Pattern.compile("[a-z0-9]([-a-z0-9]*[a-z0-9])?(\\.[a-z0-9]([-a-z0-9]*[a-z0-9])?)*");

    private UserLabels() {
    }

    /** Le refus du premier label invalide de {@code metadata}, ou {@code null}. */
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

    /** {@link #check} en {@code Mono}, évalué à l'abonnement. */
    static Mono<Void> verify(Metadata metadata, StandardErrorCodes code) {
        return Mono.defer(() -> {
            InternalException refusal = check(metadata, code);
            return refusal == null ? Mono.empty() : Mono.error(refusal);
        });
    }

    /**
     * Seuls les {@code labels} sont réservés : un {@code nodeSelector} ou une tolérance sur
     * {@code graal.systems/pool} ou {@code kubernetes.io/hostname} est un placement voulu, pas une usurpation.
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
