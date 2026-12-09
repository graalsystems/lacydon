package graal.systems.code.etl;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.code.LowCodeTemplate;
import graal.systems.code.adapter.TemplateCatalogAdapter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * La galerie de gabarits low-code LIVRÉE avec graal-api (2026-10-06) : {@code classpath:lowcode/templates/<nom>/<version>/}
 * porte {@code metadata.json} (description et paramètres) et {@code template.json} (le DAG, avec des
 * emplacements {@code {{ paramètre }}}). Lue une fois, au démarrage, hors boucle d'événements.
 *
 * <p>Un gabarit mal formé (nom ou version qui ne suivent pas le dossier, type de paramètre inconnu,
 * emplacement sans paramètre ou paramètre sans emplacement, JSON illisible) est ÉCARTÉ avec une ligne
 * ERROR, sans empêcher l'application de démarrer ; {@code EtlTemplateCatalogTest} exige qu'aucun gabarit
 * livré ne le soit.</p>
 *
 * <p>Rangé avec l'interpréteur low-code : la galerie ne sert que des DAG de ce moteur, et coupée avec lui
 * (drapeau {@code graal.code.etl-interpreter.enabled}) ses opérations répondent 501.</p>
 */
@Slf4j
@Component
public class EtlTemplateCatalog implements TemplateCatalogAdapter {

    static final String LOCATION = "classpath*:lowcode/templates/*/*/metadata.json";
    static final Set<String> TYPES = Set.of("string", "integer", "number", "boolean", "array");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*}}");
    private static final Pattern SEGMENT = Pattern.compile("[a-z0-9][a-z0-9._-]{0,63}");

    private final ObjectMapper mapper = JsonMapper.builder().build();
    private final List<LowCodeTemplate> templates;
    private final List<String> rejected = new ArrayList<>();

    public EtlTemplateCatalog() {
        this(LOCATION);
    }

    EtlTemplateCatalog(String location) {
        List<LowCodeTemplate> loaded = new ArrayList<>();
        Resource[] resources;
        try {
            resources = new PathMatchingResourcePatternResolver(EtlTemplateCatalog.class.getClassLoader()).getResources(location);
        } catch (IOException e) {
            log.error("Galerie low-code illisible ({}) : aucun gabarit", location, e);
            resources = new Resource[0];
        }
        for (Resource metadata : resources) {
            try {
                loaded.add(load(metadata));
            } catch (Exception e) {
                String where = String.valueOf(metadata.getDescription());
                this.rejected.add(where + " : " + e.getMessage());
                log.error("Gabarit low-code écarté ({}) : {}", where, e.getMessage());
            }
        }
        this.templates = Collections.unmodifiableList(loaded);
        log.info("Galerie low-code : {} gabarit(s), {} écarté(s)", this.templates.size(), this.rejected.size());
    }

    @Override
    public Flux<LowCodeTemplate> findTemplates() {
        return Flux.fromIterable(this.templates);
    }

    /** Les gabarits écartés au chargement, avec leur motif (vide pour la galerie livrée). */
    List<String> rejected() {
        return List.copyOf(this.rejected);
    }

    private LowCodeTemplate load(Resource metadataResource) throws IOException {
        String url = metadataResource.getURL().toString();
        String[] segments = url.substring(0, url.length() - "/metadata.json".length()).split("/");
        String version = segments[segments.length - 1];
        String name = segments[segments.length - 2];
        if (!SEGMENT.matcher(name).matches() || !SEGMENT.matcher(version).matches()) {
            throw new IllegalArgumentException("nom ou version hors de [a-z0-9._-] : " + name + "/" + version);
        }
        JsonNode metadata = read(metadataResource);
        JsonNode dag = read(metadataResource.createRelative("template.json"));
        if (!name.equals(metadata.path("name").asString("")) || !version.equals(metadata.path("version").asString(""))) {
            throw new IllegalArgumentException("metadata.json ne nomme pas " + name + "/" + version);
        }
        String description = metadata.path("description").asString("");
        if (description.isBlank()) {
            throw new IllegalArgumentException("description absente");
        }
        if (!dag.isObject() || !dag.path("tasks").isArray()) {
            throw new IllegalArgumentException("template.json n'est pas un DAG {id, tasks}");
        }
        List<LowCodeTemplate.Parameter> parameters = new ArrayList<>();
        TreeSet<String> declared = new TreeSet<>();
        for (JsonNode p : metadata.path("parameters")) {
            String parameterName = p.path("name").asString("");
            String type = p.path("type").asString("");
            if (!PLACEHOLDER.matcher("{{" + parameterName + "}}").matches() || !TYPES.contains(type) || !declared.add(parameterName)) {
                throw new IllegalArgumentException("paramètre invalide ou en double : " + p);
            }
            parameters.add(new LowCodeTemplate.Parameter(parameterName, type, p.path("description").asString(""), p.get("example")));
        }
        TreeSet<String> used = new TreeSet<>();
        collect(dag, used);
        if (!used.equals(declared)) {
            throw new IllegalArgumentException("emplacements " + used + " ≠ paramètres déclarés " + declared);
        }
        return new LowCodeTemplate(name, version, description, List.copyOf(parameters), dag);
    }

    private JsonNode read(Resource resource) throws IOException {
        try (InputStream in = resource.getInputStream()) {
            return this.mapper.readTree(in);
        }
    }

    private static void collect(JsonNode node, Set<String> used) {
        if (node.isContainer()) {
            node.forEach(child -> collect(child, used));
        } else if (node.isString()) {
            Matcher m = PLACEHOLDER.matcher(node.stringValue());
            while (m.find()) {
                used.add(m.group(1));
            }
        }
    }
}
