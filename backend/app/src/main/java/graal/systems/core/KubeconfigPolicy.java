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
 * Ce qu'un kubeconfig d'infrastructure a le droit de contenir (revue du 2026-09-28, R0.4).
 *
 * <p>Un kubeconfig est un <strong>contenu YAML en ligne</strong>, en clair ou prefixe par
 * {@code base64:}. Rien d'autre : ni emplacement de ressource ({@code file:}, {@code http:},
 * {@code classpath:}), ni interpolation {@code ${…}}. La valeur etait auparavant passee a
 * {@code resolveEmbeddedValue} puis a un {@code ResourceLoader} : lecture de fichiers de graal-api
 * et SSRF pour quiconque pouvait ecrire une infrastructure.</p>
 *
 * <p>Sont refuses, n'importe ou dans le document, les champs qui font executer une commande
 * ({@code exec}, {@code auth-provider}) ou lire un fichier local de graal-api
 * ({@code tokenFile}, {@code client-certificate}, {@code client-key},
 * {@code certificate-authority} ; les variantes {@code *-data} en ligne restent permises). Le
 * document est relu par SnakeYAML en {@link SafeConstructor} : la verification porte sur les cles
 * telles qu'un parseur les voit, pas sur le texte (un {@code "e\x78ec":} passerait un filtre
 * textuel).</p>
 */
public final class KubeconfigPolicy {

    public static final String BASE64_PREFIX = "base64:";

    /** Cles refusees, comparees sans tenir compte de la casse. */
    public static final Set<String> FORBIDDEN_KEYS = Set.of(
            "exec", "auth-provider",
            "tokenfile", "token-file", "client-certificate", "client-key", "certificate-authority",
            // Revue securite du 2026-09-29 : un proxy fait sortir graal-api (et le jeton du
            // ServiceAccount) vers une adresse choisie par l'auteur du kubeconfig.
            "proxy-url");

    /**
     * Refusee quand elle vaut {@code true} (booleen ou chaine) : elle desactive la verification TLS
     * de l'apiserver, donc le jeton part vers qui se presente. {@code false} reste permis.
     */
    public static final String INSECURE_SKIP_TLS_VERIFY = "insecure-skip-tls-verify";

    private KubeconfigPolicy() {
    }

    /**
     * Le contenu YAML porte par la valeur stockee : decode si prefixe {@code base64:}, tel quel
     * sinon. Ne resout jamais rien.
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

    /** La raison du refus, ou vide si le kubeconfig est acceptable. */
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
            // Deux fois la meme cle : le parseur garderait la derniere, un relecteur verrait la premiere.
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
     * Le contenu YAML, si le kubeconfig est acceptable.
     *
     * @throws IllegalArgumentException sinon, avec la raison
     */
    public static String requireAllowed(String value) {
        Optional<String> violation = violation(value);
        if (violation.isPresent()) {
            throw new IllegalArgumentException("Kubeconfig refused: " + violation.get());
        }
        return content(value);
    }

    /** Le contexte par défaut d'une cible : celui du kubeconfig ({@code current-context}), sans changement. */
    public static final String DEFAULT_CONTEXT = "default";

    /**
     * Le contenu YAML avec {@code current-context} posé sur le contexte nommé (2026-10-23 : le champ
     * {@code context} d'une cible était ignoré). Vide, nul ou {@value #DEFAULT_CONTEXT} : le contenu
     * tel quel. Le contexte doit être déclaré dans {@code contexts[]}.
     *
     * <p>On réécrit le document plutôt que d'appeler {@code Config.fromKubeconfig(context, …)} :
     * fabric8 8.0.0 marque cette surcharge « à retirer ».</p>
     *
     * @throws IllegalArgumentException si le document est illisible ou si le contexte n'y est pas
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
     * Les adresses {@code clusters[].cluster.server} du kubeconfig, dans l'ordre. Illisible : une
     * {@link IllegalArgumentException}. Sert à la règle « qui peut poser ce kubeconfig ».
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
     * ADR 0114, lot K3 (revue sécurité de #954, mineur 2) : l'adresse {@code server} du cluster du contexte COURANT
     * ({@code context} s'il est donné et déclaré, sinon {@code current-context}, sinon l'unique cluster du document), ou
     * vide quand elle ne se lit pas. Ne résout rien et ne contacte rien.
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
     * Les deux kubeconfigs désignent-ils les MÊMES clusters (adresse et autorité de chaque apiserver) ? Un
     * renouvellement de jeton ne change rien ; un autre serveur ou une autre autorité, si (revue de contrôle du
     * 2026-10-01, N3). Illisible ou refusé d'un côté ou de l'autre : non.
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
     * Une etiquette explicite ({@code !!str}, {@code !!binary}, {@code !local}…) change le type ou
     * le sens d'une valeur hors de ce qu'un kubeconfig emploie : refusee, sur les evenements du
     * parseur (une etiquette implicite y est {@code null}).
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
