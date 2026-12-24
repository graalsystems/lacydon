package graal.systems.system.doc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.representer.Representer;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.resolver.Resolver;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The document that the interactive documentation shows ({@code GET /api/v1/docs/openapi.json}): the
 * {@code merged.yaml} contract of the {@code protocol} module and its {@code common-v100.yaml}, in ONE
 * standalone document. Decision D3 of 2026-10-27 (debt 24).
 *
 * <p>What changes compared with the two files, and nothing else:</p>
 * <ul>
 *   <li>the components of {@code common-v100.yaml} go into {@code components} and the
 *       {@code common-v100.yaml#/…} references become {@code #/…}: a single request, no remote resolution
 *       (which would require the browser to redo authentication for a second file). A name already taken in
 *       {@code merged.yaml} with a different content goes in as {@code Common<Name>} (only case as of
 *       2026-10-27: {@code Details}), never by overwriting;</li>
 *   <li>{@code servers} = {@code /api/v1}: "Try it out" calls this API, on the same origin;</li>
 *   <li>the {@code X-Tenant} header parameters of the operations are removed, as the console's generated
 *       client does ({@code web/packages/api/orval/strip-x-tenant.js}): the header becomes the
 *       {@code tenant} security scheme (API key in header), which the page fills from the console
 *       session;</li>
 *   <li>the {@code internal} scheme (OAuth2 {@code clientCredentials} to {@code http://localhost}, legacy)
 *       becomes {@code bearer} (bearer token) + {@code tenant}; a public operation
 *       ({@code security: []}) stays so.</li>
 * </ul>
 * <p>Paths, operations, schemas and examples are those of the contract, as they are. Dates are not
 * reinterpreted: the YAML resolver does not have the {@code timestamp} rule (a {@code 2026-10-27} stays a
 * string, not a number of milliseconds).</p>
 */
public final class ApiDocContract {

    /** The common file that {@code merged.yaml} references; read from the classpath, like it. */
    public static final String COMMON = "common-v100.yaml";
    public static final String MERGED = "merged.yaml";
    /** The tenant header, removed from the operations and carried by the {@code tenant} security scheme. */
    public static final String TENANT_HEADER = "X-Tenant";

    private static final String COMMON_REF = COMMON + "#";

    private ApiDocContract() {
    }

    /** The document, as JSON, from the two classpath files. */
    public static byte[] fromClasspath(String server) {
        ClassLoader loader = ApiDocContract.class.getClassLoader();
        try (InputStream merged = loader.getResourceAsStream(MERGED); InputStream common = loader.getResourceAsStream(COMMON)) {
            if (merged == null || common == null) {
                throw new IllegalStateException(MERGED + " or " + COMMON + " missing from the classpath: the protocol module is not bundled");
            }
            return toJson(assemble(load(merged), load(common), server));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static byte[] toJson(Map<String, Object> document) {
        return JsonMapper.builder().build().writeValueAsBytes(document);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> load(InputStream in) {
        LoaderOptions options = new LoaderOptions();
        options.setCodePointLimit(16 * 1024 * 1024);
        Yaml yaml = new Yaml(new SafeConstructor(options), new Representer(new DumperOptions()), new DumperOptions(), options,
                new NoTimestampResolver());
        return (Map<String, Object>) yaml.load(in);
    }

    /** The standalone document (see the class). Does not modify its arguments. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> assemble(Map<String, Object> merged, Map<String, Object> common, String server) {
        Map<String, Object> mergedComponents = (Map<String, Object>) merged.getOrDefault("components", Map.of());
        Map<String, Object> commonComponents = (Map<String, Object>) common.getOrDefault("components", Map.of());
        Map<String, String> renames = renames(mergedComponents, commonComponents);

        Map<String, Object> document = (Map<String, Object>) rewrite(merged, false, renames, false);
        Map<String, Object> components = (Map<String, Object>) document.computeIfAbsent("components", k -> new LinkedHashMap<>());
        Map<String, Object> imported = (Map<String, Object>) rewrite(commonComponents, true, renames, false);
        imported.forEach((section, entries) -> {
            Map<String, Object> target = (Map<String, Object>) components.computeIfAbsent(section, k -> new LinkedHashMap<>());
            ((Map<String, Object>) entries).forEach((name, value) -> {
                String placed = renames.getOrDefault(section + "/" + name, name);
                Object existing = target.putIfAbsent(placed, value);
                if (existing != null && !Objects.equals(existing, value)) {
                    throw new IllegalStateException("components." + section + "." + placed + ": two different contents");
                }
            });
        });

        document.put("servers", List.of(Map.of("url", server, "description", "graal-api (this deployment)")));

        Map<String, Object> schemes = new LinkedHashMap<>();
        schemes.put("bearer", Map.of("type", "http", "scheme", "bearer", "bearerFormat", "JWT",
                "description", "The access token of the signed-in user (OpenID Connect, realm of the tenant)"));
        schemes.put("tenant", Map.of("type", "apiKey", "in", "header", "name", TENANT_HEADER,
                "description", "The tenant (organisation) the request acts in"));
        components.put("securitySchemes", schemes);
        List<Map<String, Object>> security = List.of(Map.of("bearer", List.of(), "tenant", List.of()));
        document.put("security", security);

        Map<String, Object> paths = (Map<String, Object>) document.getOrDefault("paths", Map.of());
        for (Object item : paths.values()) {
            Map<String, Object> pathItem = (Map<String, Object>) item;
            stripTenantHeader(pathItem);
            for (Object value : pathItem.values()) {
                if (value instanceof Map<?, ?> operation) {
                    Map<String, Object> op = (Map<String, Object>) operation;
                    stripTenantHeader(op);
                    if (op.get("security") instanceof List<?> declared && !declared.isEmpty()) {
                        op.put("security", security);
                    }
                }
            }
        }
        return document;
    }

    @SuppressWarnings("unchecked")
    private static void stripTenantHeader(Map<String, Object> holder) {
        if (holder.get("parameters") instanceof List<?> parameters) {
            List<Object> kept = new ArrayList<>();
            for (Object parameter : parameters) {
                if (parameter instanceof Map<?, ?> p && "header".equals(p.get("in"))
                        && TENANT_HEADER.equalsIgnoreCase(String.valueOf(p.get("name")))) {
                    continue;
                }
                kept.add(parameter);
            }
            if (kept.isEmpty()) {
                holder.remove("parameters");
            } else {
                holder.put("parameters", kept);
            }
        }
    }

    /**
     * The components of {@value #COMMON} whose name is already taken in {@value #MERGED} with ANOTHER content
     * (measured on 2026-10-27: {@code Details}, detail of a payment method on one side, something else on the
     * other). They go in as {@code Common<Name>} ({@code CommonDetails}); key {@code section/Name}.
     */
    @SuppressWarnings("unchecked")
    static Map<String, String> renames(Map<String, Object> mergedComponents, Map<String, Object> commonComponents) {
        Map<String, String> renames = new LinkedHashMap<>();
        commonComponents.forEach((section, entries) -> {
            Map<String, Object> taken = (Map<String, Object>) mergedComponents.getOrDefault(section, Map.of());
            ((Map<String, Object>) entries).forEach((name, value) -> {
                if (taken.containsKey(name) && !Objects.equals(taken.get(name), value)) {
                    String renamed = "Common" + name;
                    if (taken.containsKey(renamed) || ((Map<String, Object>) entries).containsKey(renamed)) {
                        throw new IllegalStateException("components." + section + "." + name + " exists in " + MERGED
                                + " AND in " + COMMON + ", and " + renamed + " is taken too");
                    }
                    renames.put(section + "/" + name, renamed);
                }
            });
        });
        return renames;
    }

    /**
     * Deep copy. Each reference ({@code $ref}, and the values of a {@code discriminator.mapping}) to
     * {@value #COMMON} becomes an internal reference; an internal reference IN {@value #COMMON}
     * ({@code fromCommon}) designates a component of that file: it follows its possible renaming.
     */
    private static Object rewrite(Object node, boolean fromCommon, Map<String, String> renames, boolean mapping) {
        if (node instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            map.forEach((key, value) -> {
                String name = String.valueOf(key);
                if (("$ref".equals(name) || mapping) && value instanceof String ref) {
                    copy.put(name, relocate(ref, fromCommon, renames));
                } else {
                    copy.put(name, rewrite(value, fromCommon, renames, "mapping".equals(name)));
                }
            });
            return copy;
        }
        if (node instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            list.forEach(value -> copy.add(rewrite(value, fromCommon, renames, false)));
            return copy;
        }
        return node;
    }

    static String relocate(String ref, boolean fromCommon, Map<String, String> renames) {
        String local;
        if (ref.startsWith(COMMON_REF)) {
            local = ref.substring(COMMON.length());
        } else if (fromCommon && ref.startsWith("#/")) {
            local = ref;
        } else {
            return ref;
        }
        // #/components/<section>/<Nom>[/…]
        String prefix = "#/components/";
        if (local.startsWith(prefix)) {
            String[] parts = local.substring(prefix.length()).split("/", 3);
            if (parts.length >= 2) {
                String renamed = renames.get(parts[0] + "/" + parts[1]);
                if (renamed != null) {
                    return prefix + parts[0] + "/" + renamed + (parts.length == 3 ? "/" + parts[2] : "");
                }
            }
        }
        return local;
    }

    /** The only booleans of YAML 1.2: {@code on}, {@code off}, {@code yes}, {@code no} remain strings. */
    static final java.util.regex.Pattern BOOL_1_2 = java.util.regex.Pattern.compile("^(?:true|True|TRUE|false|False|FALSE)$");

    /**
     * The implicit resolver of SnakeYAML, minus the {@code timestamp} rule and with the YAML 1.2 booleans:
     * what OpenAPI tools read (js-yaml of the generated client, Swagger UI), not YAML 1.1.
     */
    static final class NoTimestampResolver extends Resolver {
        @Override
        protected void addImplicitResolvers() {
            addImplicitResolver(Tag.BOOL, BOOL_1_2, "tTfF", 10);
            addImplicitResolver(Tag.INT, INT, "-+0123456789");
            addImplicitResolver(Tag.FLOAT, FLOAT, "-+0123456789.");
            addImplicitResolver(Tag.MERGE, MERGE, "<", 10);
            addImplicitResolver(Tag.NULL, NULL, "~nN\0", 10);
            addImplicitResolver(Tag.NULL, EMPTY, null, 10);
            addImplicitResolver(Tag.YAML, YAML, "!&*", 10);
        }
    }
}
