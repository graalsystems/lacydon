package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.apache.commons.lang3.StringUtils;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * L'hôte d'un espace de travail (ADR 0028) : {@code <id>.<domaine des espaces>}, une origine par
 * espace. Partagé par le relais, la chaîne de sécurité et le calcul de {@code public_url}.
 */
public final class WorkspaceHosts {

    /** Un label DNS : les id des espaces sont des UUID en minuscules. */
    private static final Pattern LABEL = Pattern.compile("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?");

    private WorkspaceHosts() {
    }

    /** Le domaine des espaces, sans point initial ni final, en minuscules ; vide s'il n'est pas configuré. */
    public static String normalize(String domain) {
        return StringUtils.strip(StringUtils.trimToEmpty(domain), ".").toLowerCase(Locale.ROOT);
    }

    /** L'espace servi par {@code host}, ou {@code null} si ce n'est pas l'hôte d'un espace. */
    public static String workspaceOf(String host, String domain) {
        String suffix = normalize(domain);
        if (host == null || suffix.isEmpty()) {
            return null;
        }
        String lower = host.toLowerCase(Locale.ROOT);
        if (!lower.endsWith("." + suffix)) {
            return null;
        }
        String label = lower.substring(0, lower.length() - suffix.length() - 1);
        return LABEL.matcher(label).matches() ? label : null;
    }

    /**
     * Vrai pour TOUT hôte sous le domaine des espaces, valide ou non ({@code a.b.<domaine>}) : le
     * wildcard NGINX les route vers graal-api, qui ne doit jamais leur servir ses propres routes.
     */
    public static boolean isUnderDomain(String host, String domain) {
        String suffix = normalize(domain);
        return host != null && !suffix.isEmpty() && host.toLowerCase(Locale.ROOT).endsWith("." + suffix);
    }

    /**
     * L'hôte BRUT de la requête : l'en-tête {@code Host} reçu, sans port. Pas l'URI, que
     * {@code ForwardedHeaderTransformer} réécrit d'après des en-têtes {@code Forwarded} que le client
     * peut forger ; le {@code Host}, lui, est celui que NGINX a fait correspondre au VirtualServer.
     */
    public static String rawHost(String hostHeader) {
        if (hostHeader == null) {
            return null;
        }
        String host = hostHeader.trim();
        if (host.startsWith("[")) {
            return host;
        }
        int colon = host.indexOf(':');
        return colon < 0 ? host : host.substring(0, colon);
    }

    /** L'origine publique de l'espace : {@code https://<id>.<domaine>}. */
    public static String origin(String workspaceId, String domain) {
        return "https://" + workspaceId + "." + normalize(domain);
    }
}
