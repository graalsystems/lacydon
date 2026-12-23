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
 * The host of a workspace (ADR 0028): {@code <id>.<workspaces domain>}, one origin per
 * workspace. Shared by the relay, the security chain and the computation of {@code public_url}.
 */
public final class WorkspaceHosts {

    /** A DNS label: workspace ids are lower-case UUIDs. */
    private static final Pattern LABEL = Pattern.compile("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?");

    private WorkspaceHosts() {
    }

    /** The workspaces domain, without leading or trailing dot, in lower case; empty if not configured. */
    public static String normalize(String domain) {
        return StringUtils.strip(StringUtils.trimToEmpty(domain), ".").toLowerCase(Locale.ROOT);
    }

    /** The workspace served by {@code host}, or {@code null} if it is not a workspace host. */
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
     * True for ANY host under the workspaces domain, valid or not ({@code a.b.<domain>}): the
     * NGINX wildcard routes them to graal-api, which must never serve them its own routes.
     */
    public static boolean isUnderDomain(String host, String domain) {
        String suffix = normalize(domain);
        return host != null && !suffix.isEmpty() && host.toLowerCase(Locale.ROOT).endsWith("." + suffix);
    }

    /**
     * The RAW host of the request: the received {@code Host} header, without port. Not the URI, which
     * {@code ForwardedHeaderTransformer} rewrites from {@code Forwarded} headers that the client
     * can forge; the {@code Host} is the one NGINX matched to the VirtualServer.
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

    /** The public origin of the workspace: {@code https://<id>.<domain>}. */
    public static String origin(String workspaceId, String domain) {
        return "https://" + workspaceId + "." + normalize(domain);
    }
}
