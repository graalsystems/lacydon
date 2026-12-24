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
 * The low-code template gallery SHIPPED with graal-api (2026-10-06): {@code
 * classpath:lowcode/templates/<name>/<version>/}
 * holds {@code metadata.json} (description and parameters) and {@code template.json} (the DAG, with
 * placeholders {@code {{ parameter }}}). Read once, at startup, off the event loop.
 *
 * <p>A malformed template (name or version that do not follow the folder, unknown parameter type,
 * placeholder without a parameter or parameter without a placeholder, unreadable JSON) is DISCARDED with an
 * ERROR line, without preventing the application from starting; {@code EtlTemplateCatalogTest} requires that no
 * shipped template be.</p>
 *
 * <p>Filed with the low-code interpreter: the gallery only serves DAGs of that engine, and when turned off with
 * it
 * (flag {@code graal.code.etl-interpreter.enabled}) its operations answer 501.</p>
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
            log.error("Unreadable low-code gallery ({}): no template", location, e);
            resources = new Resource[0];
        }
        for (Resource metadata : resources) {
            try {
                loaded.add(load(metadata));
            } catch (Exception e) {
                String where = String.valueOf(metadata.getDescription());
                this.rejected.add(where + ": " + e.getMessage());
                log.error("Low-code template discarded ({}): {}", where, e.getMessage());
            }
        }
        this.templates = Collections.unmodifiableList(loaded);
        log.info("Low-code gallery: {} template(s), {} discarded", this.templates.size(), this.rejected.size());
    }

    @Override
    public Flux<LowCodeTemplate> findTemplates() {
        return Flux.fromIterable(this.templates);
    }

    /** The templates discarded at load time, with their reason (empty for the shipped gallery). */
    List<String> rejected() {
        return List.copyOf(this.rejected);
    }

    private LowCodeTemplate load(Resource metadataResource) throws IOException {
        String url = metadataResource.getURL().toString();
        String[] segments = url.substring(0, url.length() - "/metadata.json".length()).split("/");
        String version = segments[segments.length - 1];
        String name = segments[segments.length - 2];
        if (!SEGMENT.matcher(name).matches() || !SEGMENT.matcher(version).matches()) {
            throw new IllegalArgumentException("name or version outside [a-z0-9._-]: " + name + "/" + version);
        }
        JsonNode metadata = read(metadataResource);
        JsonNode dag = read(metadataResource.createRelative("template.json"));
        if (!name.equals(metadata.path("name").asString("")) || !version.equals(metadata.path("version").asString(""))) {
            throw new IllegalArgumentException("metadata.json does not name " + name + "/" + version);
        }
        String description = metadata.path("description").asString("");
        if (description.isBlank()) {
            throw new IllegalArgumentException("missing description");
        }
        if (!dag.isObject() || !dag.path("tasks").isArray()) {
            throw new IllegalArgumentException("template.json is not a DAG {id, tasks}");
        }
        List<LowCodeTemplate.Parameter> parameters = new ArrayList<>();
        TreeSet<String> declared = new TreeSet<>();
        for (JsonNode p : metadata.path("parameters")) {
            String parameterName = p.path("name").asString("");
            String type = p.path("type").asString("");
            if (!PLACEHOLDER.matcher("{{" + parameterName + "}}").matches() || !TYPES.contains(type) || !declared.add(parameterName)) {
                throw new IllegalArgumentException("invalid or duplicate parameter: " + p);
            }
            parameters.add(new LowCodeTemplate.Parameter(parameterName, type, p.path("description").asString(""), p.get("example")));
        }
        TreeSet<String> used = new TreeSet<>();
        collect(dag, used);
        if (!used.equals(declared)) {
            throw new IllegalArgumentException("placeholders " + used + " ≠ declared parameters " + declared);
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
