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
 * Le document que montre la documentation interactive ({@code GET /api/v1/docs/openapi.json}) : le
 * contrat {@code merged.yaml} du module {@code protocol} et son {@code common-v100.yaml}, en UN document
 * autonome. Décision D3 du 2026-10-27 (dette 24).
 *
 * <p>Ce qui change par rapport aux deux fichiers, et rien d'autre :</p>
 * <ul>
 *   <li>les composants de {@code common-v100.yaml} entrent dans {@code components} et les références
 *       {@code common-v100.yaml#/…} deviennent {@code #/…} : une seule requête, pas de résolution distante
 *       (qui demanderait au navigateur de refaire l'authentification pour un second fichier). Un nom déjà
 *       pris dans {@code merged.yaml} avec un contenu différent entre sous {@code Common<Nom>} (seul cas au
 *       2026-10-27 : {@code Details}), jamais par écrasement ;</li>
 *   <li>{@code servers} = {@code /api/v1} : « Try it out » appelle cette API, sur la même origine ;</li>
 *   <li>les paramètres d'en-tête {@code X-Tenant} des opérations sont retirés, comme le fait le client
 *       généré de la console ({@code web/packages/api/orval/strip-x-tenant.js}) : l'en-tête devient le
 *       schéma de sécurité {@code tenant} (clé d'API en en-tête), que la page renseigne depuis la session
 *       de la console ;</li>
 *   <li>le schéma {@code internal} (OAuth2 {@code clientCredentials} vers {@code http://localhost}, legacy)
 *       devient {@code bearer} (jeton porteur) + {@code tenant} ; une opération publique
 *       ({@code security: []}) le reste.</li>
 * </ul>
 * <p>Chemins, opérations, schémas et exemples sont ceux du contrat, tels quels. Les dates ne sont pas
 * réinterprétées : le résolveur YAML n'a pas la règle {@code timestamp} (un {@code 2026-10-27} reste une
 * chaîne, pas un nombre de millisecondes).</p>
 */
public final class ApiDocContract {

    /** Le fichier commun que {@code merged.yaml} référence ; lu sur le classpath, comme lui. */
    public static final String COMMON = "common-v100.yaml";
    public static final String MERGED = "merged.yaml";
    /** L'en-tête du locataire, retiré des opérations et porté par le schéma de sécurité {@code tenant}. */
    public static final String TENANT_HEADER = "X-Tenant";

    private static final String COMMON_REF = COMMON + "#";

    private ApiDocContract() {
    }

    /** Le document, en JSON, depuis les deux fichiers du classpath. */
    public static byte[] fromClasspath(String server) {
        ClassLoader loader = ApiDocContract.class.getClassLoader();
        try (InputStream merged = loader.getResourceAsStream(MERGED); InputStream common = loader.getResourceAsStream(COMMON)) {
            if (merged == null || common == null) {
                throw new IllegalStateException(MERGED + " ou " + COMMON + " absent du classpath : le module protocol n'est pas embarqué");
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

    /** Le document autonome (voir la classe). Ne modifie pas ses arguments. */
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
                    throw new IllegalStateException("components." + section + "." + placed + " : deux contenus différents");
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
     * Les composants de {@value #COMMON} dont le nom est déjà pris dans {@value #MERGED} avec un AUTRE contenu
     * (mesuré le 2026-10-27 : {@code Details}, détail d'un moyen de paiement d'un côté, autre chose de l'autre).
     * Ils entrent sous {@code Common<Nom>} ({@code CommonDetails}) ; clé {@code section/Nom}.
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
                        throw new IllegalStateException("components." + section + "." + name + " existe dans " + MERGED
                                + " ET dans " + COMMON + ", et " + renamed + " est pris aussi");
                    }
                    renames.put(section + "/" + name, renamed);
                }
            });
        });
        return renames;
    }

    /**
     * Copie profonde. Chaque référence ({@code $ref}, et les valeurs d'un {@code discriminator.mapping}) vers
     * {@value #COMMON} devient une référence interne ; une référence interne À {@value #COMMON}
     * ({@code fromCommon}) désigne un composant de ce fichier : elle suit son renommage éventuel.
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

    /** Les seuls booléens de YAML 1.2 : {@code on}, {@code off}, {@code yes}, {@code no} restent des chaînes. */
    static final java.util.regex.Pattern BOOL_1_2 = java.util.regex.Pattern.compile("^(?:true|True|TRUE|false|False|FALSE)$");

    /**
     * Le résolveur implicite de SnakeYAML, moins la règle {@code timestamp} et avec les booléens de YAML 1.2 :
     * ce que lisent les outils OpenAPI (js-yaml du client généré, Swagger UI), pas YAML 1.1.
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
