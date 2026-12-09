package graal.systems.code.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.code.LowCodeAction;
import graal.systems.code.LowCodeTemplate;
import graal.systems.code.StandardErrorCodes;
import graal.systems.code.adapter.InterpreterAdapter;
import graal.systems.code.adapter.TemplateCatalogAdapter;
import graal.systems.code.port.LowCodeManagerInputPort;
import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.StringBlob;
import graal.systems.core.Tenant;
import graal.systems.core.lowcode.LowCodeLanguages;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.MimeType;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * La galerie de gabarits low-code et les actions sur un DAG (2026-10-06, {@code feat/501-sessions-templates}).
 *
 * <h2>Galerie</h2>
 * <p>ADR 0009 : la galerie du legacy (synchronisée depuis un dépôt GitHub figé, stockée dans un schéma
 * {@code s_lowcode} du service Python) est supprimée du moteur ; « sa place est graal-api ». Elle est
 * réécrite ici sur un catalogue LIVRÉ avec l'application ({@link TemplateCatalogAdapter}). Le rendu ne
 * passe plus par Jinja2 sur le TEXTE du JSON (le legacy collait la valeur brute dans le gabarit, donc une
 * valeur contenant {@code "} réécrivait le DAG) : il remplace des valeurs dans l'ARBRE du DAG. Un nœud
 * texte qui vaut exactement {@code {{ p }}} prend la valeur typée du paramètre (nombre, booléen, tableau) ;
 * un emplacement au milieu d'un texte y est inséré comme texte. Rien d'autre n'est interprété.</p>
 *
 * <h2>Actions</h2>
 * <p>{@code GET /tasks/actions} et {@code POST /tasks/actions} exposent la route du moteur que
 * {@code EtlInterpreter} appelle déjà pour {@code POST /code?download|verify} : même validation du langage
 * ({@link LowCodeLanguages}), même interpréteur ({@code source = etl}).</p>
 *
 * <p>Droits, sur le LOCATAIRE, vérifiés avant toute validation de l'entrée : {@code /lowcode/read} pour
 * lire, {@code /lowcode/execute} pour rendre ou appliquer.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class LowCodeManager implements LowCodeManagerInputPort {

    /** La source des actions : l'interpréteur low-code, choisi comme {@code CodeManager} le choisit. */
    static final String SOURCE = "etl";

    static final List<LowCodeAction> ACTIONS = List.of(
            new LowCodeAction("code", "Generate the code of a DAG for a language (zip archive with the code and its requirements)"),
            new LowCodeAction("verify", "Check a DAG: column schema of each task and frameworks able to run it"));

    static final Set<String> TYPES = Set.of("string", "integer", "number", "boolean", "array");

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*}}");

    private final RbacService rbacService;
    private final TemplateCatalogAdapter templateCatalogAdapter;
    private final List<InterpreterAdapter> interpreterAdapters;

    // --- galerie -----------------------------------------------------------------------------------

    @Override
    public Flux<LowCodeTemplate> findTemplates(Tenant tenant) {
        return read(tenant, this.templateCatalogAdapter.findTemplates()
                .collectList()
                .flatMapMany(all -> {
                    Map<String, LowCodeTemplate> latest = new LinkedHashMap<>();
                    all.stream()
                            .sorted(Comparator.comparing(LowCodeTemplate::name).thenComparing(LowCodeTemplate::version, VERSIONS))
                            .forEach(t -> latest.put(t.name(), t));
                    return Flux.fromIterable(latest.values());
                }));
    }

    @Override
    public Flux<String> findTemplateVersions(Tenant tenant, String name) {
        return read(tenant, this.templateCatalogAdapter.findTemplates()
                .filter(t -> t.name().equals(name))
                .map(LowCodeTemplate::version)
                .sort(VERSIONS));
    }

    @Override
    public Mono<LowCodeTemplate> findTemplate(Tenant tenant, String name, String version) {
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.LOWCODE_READ,
                find(name, version));
    }

    @Override
    public Mono<JsonNode> renderTemplate(Tenant tenant, String name, String version, JsonNode values) {
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.LOWCODE_EXECUTE,
                find(name, version).map(template -> render(template, values)));
    }

    private Mono<LowCodeTemplate> find(String name, String version) {
        return this.templateCatalogAdapter.findTemplates()
                .filter(t -> t.name().equals(name) && t.version().equals(version))
                .next();
    }

    private <T> Flux<T> read(Tenant tenant, Flux<T> flux) {
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.LOWCODE_READ, flux);
    }

    /**
     * Les versions dans l'ordre numérique de leurs segments ({@code 1.9.0 < 1.10.0}), un segment non
     * numérique comparé comme texte après les numériques.
     */
    static final Comparator<String> VERSIONS = (a, b) -> {
        String[] x = a.split("\\.");
        String[] y = b.split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            String p = i < x.length ? x[i] : "0";
            String q = i < y.length ? y[i] : "0";
            boolean pn = p.matches("\\d{1,9}");
            boolean qn = q.matches("\\d{1,9}");
            int c = pn && qn ? Integer.compare(Integer.parseInt(p), Integer.parseInt(q))
                    : pn ? -1 : qn ? 1 : p.compareTo(q);
            if (c != 0) {
                return c;
            }
        }
        return 0;
    };

    /** Le DAG rempli. Toute valeur déclarée est exigée, toute valeur non déclarée est refusée. */
    static JsonNode render(LowCodeTemplate template, JsonNode values) {
        if (values == null || !values.isObject()) {
            throw invalid(template, "the body must be an object {parameter: value}");
        }
        Map<String, LowCodeTemplate.Parameter> declared = new LinkedHashMap<>();
        template.parameters().forEach(p -> declared.put(p.name(), p));
        List<String> problems = new ArrayList<>();
        TreeSet<String> missing = new TreeSet<>(declared.keySet());
        missing.removeAll(values.propertyNames());
        if (!missing.isEmpty()) {
            problems.add("missing " + String.join(", ", missing));
        }
        TreeSet<String> unknown = new TreeSet<>(values.propertyNames());
        unknown.removeAll(declared.keySet());
        if (!unknown.isEmpty()) {
            problems.add("unknown " + String.join(", ", unknown));
        }
        declared.forEach((name, parameter) -> {
            JsonNode value = values.get(name);
            if (value != null && !hasType(value, parameter.type())) {
                problems.add(name + " must be " + parameter.type());
            }
        });
        if (!problems.isEmpty()) {
            throw invalid(template, String.join("; ", problems));
        }
        return fill(template.dag(), values);
    }

    static boolean hasType(JsonNode value, String type) {
        return switch (type) {
            case "string" -> value.isString();
            case "integer" -> value.isIntegralNumber();
            case "number" -> value.isNumber();
            case "boolean" -> value.isBoolean();
            case "array" -> value.isArray();
            default -> false;
        };
    }

    /** Remplace les emplacements dans une COPIE de l'arbre : les clés ne sont jamais réécrites, seules les valeurs. */
    static JsonNode fill(JsonNode node, JsonNode values) {
        if (node.isObject()) {
            ObjectNode copy = JsonNodeFactory.instance.objectNode();
            node.properties().forEach(e -> copy.set(e.getKey(), fill(e.getValue(), values)));
            return copy;
        }
        if (node.isArray()) {
            ArrayNode copy = JsonNodeFactory.instance.arrayNode();
            node.forEach(item -> copy.add(fill(item, values)));
            return copy;
        }
        if (!node.isString()) {
            return node.deepCopy();
        }
        String text = node.stringValue();
        Matcher whole = PLACEHOLDER.matcher(text);
        if (whole.matches()) {
            return values.get(whole.group(1)).deepCopy();
        }
        Matcher matcher = PLACEHOLDER.matcher(text);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            JsonNode value = values.get(matcher.group(1));
            String replacement = value.isString() ? value.stringValue() : value.toString();
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return JsonNodeFactory.instance.stringNode(out.toString());
    }

    private static RuntimeException invalid(LowCodeTemplate template, String reason) {
        return StandardErrorCodes.TEMPLATE_INVALID_VALUES.wrapAsException(template.name() + "/" + template.version(), reason);
    }

    // --- actions -----------------------------------------------------------------------------------

    @Override
    public Flux<LowCodeAction> findTaskActions(Tenant tenant) {
        return read(tenant, Flux.fromIterable(ACTIONS));
    }

    @Override
    public Mono<Blob> applyTask(Tenant tenant, JsonNode action) {
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.LOWCODE_EXECUTE,
                Mono.defer(() -> apply(tenant, action)));
    }

    private Mono<Blob> apply(Tenant tenant, JsonNode action) {
        if (action == null || !action.isObject()) {
            return Mono.error(StandardErrorCodes.TASK_ACTION_INVALID.wrapAsException("the body must be an object {type, language, dag}"));
        }
        String type = action.path("type").asString("");
        if (ACTIONS.stream().noneMatch(a -> a.type().equals(type))) {
            return Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("type", "code, verify", type));
        }
        String language = action.path("language").asString("");
        if (LowCodeLanguages.languageFor(language).isEmpty()) {
            return Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                    "language", String.join(", ", LowCodeLanguages.SUPPORTED_MODES), language));
        }
        JsonNode dag = action.get("dag");
        if (dag == null || !dag.isObject()) {
            return Mono.error(SharedErrorCodes.MISSING_PARAMETER.wrapAsException("dag"));
        }
        InterpreterAdapter interpreter = this.interpreterAdapters.stream()
                .filter(i -> i.isSupported(tenant, SOURCE, language))
                .findFirst()
                .orElse(null);
        if (interpreter == null) {
            return Mono.error(StandardErrorCodes.LANGUAGE_CONFIGURATION_ERROR.wrapAsException(SOURCE, language));
        }
        String program = dag.toString();
        if ("verify".equals(type)) {
            return interpreter.check(program, SOURCE, language).map(LowCodeManager::json);
        }
        return interpreter.isValid(program, SOURCE, language)
                .then(interpreter.translate(program, SOURCE, language));
    }

    private static Blob json(String report) {
        BlobMetadata metadata = new BlobMetadata();
        metadata.setContentType(MimeType.valueOf("application/json"));
        metadata.setSize((long) report.getBytes(StandardCharsets.UTF_8).length);
        metadata.setFilename("verify.json");
        return new StringBlob(metadata, report);
    }
}
