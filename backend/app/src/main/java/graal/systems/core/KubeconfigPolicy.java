package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 LAYER4
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.events.CollectionStartEvent;
import org.yaml.snakeyaml.events.Event;
import org.yaml.snakeyaml.events.ScalarEvent;

import java.io.StringReader;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * What an infrastructure kubeconfig is allowed to contain (review of 2026-09-28, R0.4).
 *
 * <p>A kubeconfig is <strong>inline YAML content</strong>, in clear text or prefixed with
 * {@code base64:}. Nothing else: no resource location ({@code file:}, {@code http:},
 * {@code classpath:}), no {@code ${…}} interpolation. The value used to be passed to
 * {@code resolveEmbeddedValue} then to a {@code ResourceLoader}: reading of graal-api files
 * and SSRF for anyone who could write an infrastructure.</p>
 *
 * <p>Refused, anywhere in the document, are the fields that execute a command
 * ({@code exec}, {@code auth-provider}) or read a local file of graal-api
 * ({@code tokenFile}, {@code client-certificate}, {@code client-key},
 * {@code certificate-authority}; the inline {@code *-data} variants remain allowed). The
 * document is read back by SnakeYAML with a {@link SafeConstructor}: the check covers the keys
 * as a parser sees them, not the text (a {@code "e\x78ec":} would pass a textual
 * filter).</p>
 */
public final class KubeconfigPolicy {

    public static final String BASE64_PREFIX = "base64:";

    /** Refused keys, compared case-insensitively. */
    public static final Set<String> FORBIDDEN_KEYS = Set.of(
            "exec", "auth-provider",
            "tokenfile", "token-file", "client-certificate", "client-key", "certificate-authority",
            // Security review of 2026-09-29: a proxy makes graal-api (and the ServiceAccount
            // token) go out to an address chosen by the author of the kubeconfig.
            "proxy-url");

    /**
     * Refused when it is {@code true} (boolean or string): it disables TLS verification
     * of the apiserver, so the token goes to whoever answers. {@code false} remains allowed.
     */
    public static final String INSECURE_SKIP_TLS_VERIFY = "insecure-skip-tls-verify";

    private KubeconfigPolicy() {
    }

    /**
     * The YAML content carried by the stored value: decoded if prefixed with {@code base64:}, as is
     * otherwise. Never resolves anything.
     */
    public static String content(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.startsWith(BASE64_PREFIX)) {
            return new String(Base64.getMimeDecoder().decode(trimmed.substring(BASE64_PREFIX.length())), StandardCharsets.UTF_8);
        }
        return value;
    }

    /** The reason for refusal, or empty if the kubeconfig is acceptable. */
    public static Optional<String> violation(String value) {
        if (value == null || value.isBlank()) {
            return Optional.of("empty kubeconfig");
        }
        String content;
        try {
            content = content(value);
        } catch (IllegalArgumentException e) {
            return Optional.of("invalid base64 content");
        }
        Iterable<Object> documents;
        int count = 0;
        try {
            LoaderOptions options = new LoaderOptions();
            // The same key twice: the parser would keep the last one, a reviewer would see the first.
            options.setAllowDuplicateKeys(false);
            Optional<String> tag = findExplicitTag(content, options);
            if (tag.isPresent()) {
                return tag;
            }
            documents = new Yaml(new SafeConstructor(options)).loadAll(content);
            for (Object document : documents) {
                count++;
                if (!(document instanceof Map<?, ?> map)) {
                    return Optional.of("not an inline kubeconfig document (a location such as file:, http: or classpath: is not accepted)");
                }
                Optional<String> forbidden = findForbiddenKey(map);
                if (forbidden.isPresent()) {
                    return Optional.of("field '" + forbidden.get() + "' is forbidden");
                }
            }
        } catch (RuntimeException e) {
            return Optional.of("unreadable YAML");
        }
        if (count == 0) {
            return Optional.of("empty kubeconfig");
        }
        return Optional.empty();
    }

    /**
     * The YAML content, if the kubeconfig is acceptable.
     *
     * @throws IllegalArgumentException otherwise, with the reason
     */
    public static String requireAllowed(String value) {
        Optional<String> violation = violation(value);
        if (violation.isPresent()) {
            throw new IllegalArgumentException("Kubeconfig refused: " + violation.get());
        }
        return content(value);
    }

    /** The default context of a target: that of the kubeconfig ({@code current-context}), unchanged. */
    public static final String DEFAULT_CONTEXT = "default";

    /**
     * The YAML content with {@code current-context} set to the named context (2026-10-23: the
     * {@code context} field of a target was ignored). Empty, null or {@value #DEFAULT_CONTEXT}: the content
     * as is. The context must be declared in {@code contexts[]}.
     *
     * <p>The document is rewritten rather than calling {@code Config.fromKubeconfig(context, …)}:
     * fabric8 8.0.0 marks that overload "for removal".</p>
     *
     * @throws IllegalArgumentException if the document is unreadable or the context is not in it
     */
    public static String withContext(String content, String context) {
        if (context == null || context.isBlank() || DEFAULT_CONTEXT.equals(context.trim())) {
            return content;
        }
        String name = context.trim();
        Map<String, Object> document = document(content);
        boolean declared = document.get("contexts") instanceof List<?> contexts && contexts.stream()
                .anyMatch(c -> c instanceof Map<?, ?> named && name.equals(String.valueOf(named.get("name"))));
        if (!declared) {
            throw new IllegalArgumentException("context '" + name + "' is not declared in the kubeconfig");
        }
        document.put("current-context", name);
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        return new Yaml(options).dump(document);
    }

    /**
     * The {@code clusters[].cluster.server} addresses of the kubeconfig, in order. Unreadable: an
     * {@link IllegalArgumentException}. Serves the rule "who may set this kubeconfig".
     */
    public static List<String> servers(String content) {
        List<String> servers = new ArrayList<>();
        Object clusters = document(content).get("clusters");
        if (clusters instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> named && named.get("cluster") instanceof Map<?, ?> cluster
                        && cluster.get("server") != null) {
                    servers.add(String.valueOf(cluster.get("server")).trim());
                } else {
                    throw new IllegalArgumentException("a cluster entry has no 'cluster.server'");
                }
            }
        }
        return servers;
    }

    /**
     * ADR 0114, lot K3 (security review of #954, minor 2): the {@code server} address of the cluster of the CURRENT
     * context ({@code context} if given and declared, otherwise {@code current-context}, otherwise the only cluster
     * of the
     * document), or empty when it cannot be read. Resolves nothing and contacts nothing.
     */
    public static Optional<String> currentServer(String content, String context) {
        try {
            Map<String, Object> document = document(withContext(content, context));
            if (!(document.get("clusters") instanceof List<?> clusters) || clusters.isEmpty()) {
                return Optional.empty();
            }
            String clusterName = null;
            Object current = document.get("current-context");
            if (current != null && document.get("contexts") instanceof List<?> contexts) {
                for (Object item : contexts) {
                    if (item instanceof Map<?, ?> named && String.valueOf(current).equals(String.valueOf(named.get("name")))
                            && named.get("context") instanceof Map<?, ?> ctx && ctx.get("cluster") != null) {
                        clusterName = String.valueOf(ctx.get("cluster"));
                    }
                }
            }
            for (Object item : clusters) {
                if (item instanceof Map<?, ?> named && named.get("cluster") instanceof Map<?, ?> cluster && cluster.get("server") != null
                        && (clusterName == null ? clusters.size() == 1 : clusterName.equals(String.valueOf(named.get("name"))))) {
                    String server = String.valueOf(cluster.get("server")).trim();
                    return server.isEmpty() ? Optional.empty() : Optional.of(server);
                }
            }
            return Optional.empty();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * Do the two kubeconfigs designate the SAME clusters (address and authority of each apiserver)? A
     * token renewal changes nothing; another server or another authority does (control review of
     * 2026-10-01, N3). Unreadable or refused on either side: no.
     */
    public static boolean sameClusters(String before, String after) {
        if (java.util.Objects.equals(before, after)) {
            return true;
        }
        java.util.Set<String> a = clusterIdentities(before);
        java.util.Set<String> b = clusterIdentities(after);
        return !a.isEmpty() && a.equals(b);
    }

    private static java.util.Set<String> clusterIdentities(String kubeconfig) {
        java.util.Set<String> identities = new java.util.TreeSet<>();
        if (kubeconfig == null) {
            return identities;
        }
        try {
            Object clusters = document(requireAllowed(kubeconfig)).get("clusters");
            if (clusters instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Map<?, ?> named && named.get("cluster") instanceof Map<?, ?> cluster) {
                        identities.add(cluster.get("server") + "|" + cluster.get("certificate-authority-data"));
                    }
                }
            }
        } catch (RuntimeException e) {
            return java.util.Set.of();
        }
        return identities;
    }

    private static Map<String, Object> document(String content) {
        Object loaded;
        try {
            loaded = new Yaml(new SafeConstructor(new LoaderOptions())).load(content);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("unreadable YAML");
        }
        if (!(loaded instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("not an inline kubeconfig document");
        }
        Map<String, Object> document = new LinkedHashMap<>();
        map.forEach((k, v) -> document.put(String.valueOf(k), v));
        return document;
    }

    /**
     * An explicit tag ({@code !!str}, {@code !!binary}, {@code !local}…) changes the type or
     * the meaning of a value outside what a kubeconfig uses: refused, on the parser
     * events (an implicit tag is {@code null} there).
     */
    private static Optional<String> findExplicitTag(String content, LoaderOptions options) {
        for (Event event : new Yaml(new SafeConstructor(options)).parse(new StringReader(content))) {
            String tag = event instanceof ScalarEvent scalar ? scalar.getTag()
                    : event instanceof CollectionStartEvent collection ? collection.getTag() : null;
            if (tag != null) {
                return Optional.of("explicit YAML tags are forbidden");
            }
        }
        return Optional.empty();
    }

    private static Optional<String> findForbiddenKey(Object node) {
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) {
                    return Optional.of("non-string key " + entry.getKey());
                }
                if (FORBIDDEN_KEYS.contains(key.toLowerCase(Locale.ROOT))) {
                    return Optional.of(key);
                }
                if (INSECURE_SKIP_TLS_VERIFY.equalsIgnoreCase(key)
                        && "true".equalsIgnoreCase(String.valueOf(entry.getValue()).trim())) {
                    return Optional.of(key);
                }
                Optional<String> nested = findForbiddenKey(entry.getValue());
                if (nested.isPresent()) {
                    return nested;
                }
            }
        } else if (node instanceof Collection<?> collection) {
            for (Object item : collection) {
                Optional<String> nested = findForbiddenKey(item);
                if (nested.isPresent()) {
                    return nested;
                }
            }
        }
        return Optional.empty();
    }
}
