package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.apache.iceberg.exceptions.BadRequestException;
import org.apache.iceberg.exceptions.ForbiddenException;
import org.springframework.http.HttpMethod;
import org.springframework.web.util.UriUtils;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a request of a RUN to the relay of Polaris reaches, while the reads of the lake are governed (ADR 0136). A list of
 * what may pass, not of what may not: a request that is in none of these shapes is refused, so that an operation a later
 * catalog adds does not go round the rules.
 */
final class LakeRelayRules {

    /**
     * What to ask of one table before relaying: {@code record} when the answer hands over its files, {@code creation} when
     * the name is that of a table about to be written ({@link LakeFiles#create}).
     */
    record Asked(String table, boolean record, boolean creation) {
    }

    private static final String PREFIX = "^v1/[^/]+/";
    private static final Pattern CONFIG = Pattern.compile("^v1/config$");
    private static final Pattern NAMESPACES = Pattern.compile(PREFIX + "namespaces$");
    private static final Pattern NAMESPACE = Pattern.compile(PREFIX + "namespaces/[^/]+$");
    private static final Pattern NAMESPACE_PROPERTIES = Pattern.compile(PREFIX + "namespaces/[^/]+/properties$");
    private static final Pattern VIEWS = Pattern.compile(PREFIX + "(namespaces/[^/]+/views(/[^/]+)?|views/rename)$");
    private static final Pattern TABLES = Pattern.compile(PREFIX + "namespaces/([^/]+)/tables$");
    private static final Pattern TABLE = Pattern.compile(PREFIX + "namespaces/([^/]+)/tables/([^/]+)$");
    /** Everything under a table that yields data or credentials. */
    private static final Pattern TABLE_FILES = Pattern.compile(PREFIX + "namespaces/([^/]+)/tables/([^/]+)/(credentials|tasks|plan(/[^/]+)?)$");
    private static final Pattern TABLE_METRICS = Pattern.compile(PREFIX + "namespaces/[^/]+/tables/[^/]+/metrics$");
    private static final Pattern RENAME = Pattern.compile(PREFIX + "tables/rename$");
    private static final Pattern TRANSACTION = Pattern.compile(PREFIX + "transactions/commit$");

    private static final JsonMapper JSON = JsonMapper.builder()
            // Two readers of one body must see the same thing: no key twice, nothing after the value.
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private LakeRelayRules() {
    }

    /** True when what is asked depends on the body: it must then be read whole before anything is relayed. */
    static boolean needsBody(HttpMethod method, String tail) {
        return HttpMethod.POST.equals(method) && !TABLE_METRICS.matcher(tail).matches() && !TABLE_FILES.matcher(tail).matches();
    }

    /**
     * @param namespace the tenant's: the only one whose tables the rules describe
     * @param root      where the tables of the namespace are created ({@code s3://…/t_x/})
     * @param body      {@code null} unless {@link #needsBody}
     * @return the tables to ask about, empty when the request yields nothing of a table
     * @throws ForbiddenException  the request is of no shape that may pass
     * @throws BadRequestException its body cannot be read
     */
    static List<Asked> asked(HttpMethod method, String tail, String namespace, String root, byte[] body) {
        Matcher m = TABLE_FILES.matcher(tail);
        if (m.matches()) {
            return tables(namespace, m.group(1), m.group(2), true, false);
        }
        m = TABLE.matcher(tail);
        if (m.matches()) {
            if (HttpMethod.HEAD.equals(method)) {
                return List.of();
            }
            boolean load = HttpMethod.GET.equals(method);
            JsonNode commit = HttpMethod.POST.equals(method) ? parse(body) : null;
            List<Asked> asked = tables(namespace, m.group(1), m.group(2), load, commit != null && creates(commit));
            if (commit != null) {
                // Every name the path may stand for has its own directory: the body may only designate that of all of them.
                asked.forEach(a -> guardLocations(commit, root + a.table()));
            }
            return asked;
        }
        m = TABLES.matcher(tail);
        if (m.matches()) {
            if (!HttpMethod.POST.equals(method)) {
                return List.of();
            }
            own(namespace, decoded(m.group(1)));
            JsonNode create = parse(body);
            String name = name(create.path("name"));
            guardLocations(create, root + name);
            return List.of(new Asked(name, true, true));
        }
        if (RENAME.matcher(tail).matches() && HttpMethod.POST.equals(method)) {
            JsonNode rename = parse(body);
            // Renamed, a table would be another one to the rules: the source is what must be open.
            return List.of(identified(namespace, rename.path("source"), false),
                    identified(namespace, rename.path("destination"), true));
        }
        if (TRANSACTION.matcher(tail).matches() && HttpMethod.POST.equals(method)) {
            JsonNode changes = parse(body).path("table-changes");
            List<Asked> asked = new ArrayList<>();
            changes.forEach(change -> {
                Asked one = identified(namespace, change.path("identifier"), creates(change));
                guardLocations(change, root + one.table());
                asked.add(one);
            });
            if (asked.isEmpty()) {
                throw new BadRequestException("table-changes is required");
            }
            return asked;
        }
        if (VIEWS.matcher(tail).matches() && HttpMethod.POST.equals(method)) {
            // A view declares locations too: none of them may be chosen.
            guardLocations(parse(body), null);
            return List.of();
        }
        boolean read = HttpMethod.GET.equals(method) || HttpMethod.HEAD.equals(method);
        if (CONFIG.matcher(tail).matches() && read
                || NAMESPACES.matcher(tail).matches() && read
                || NAMESPACE.matcher(tail).matches() && (read || HttpMethod.DELETE.equals(method))
                || VIEWS.matcher(tail).matches()
                || TABLE_METRICS.matcher(tail).matches()) {
            return List.of();
        }
        if ((NAMESPACES.matcher(tail).matches() || NAMESPACE_PROPERTIES.matcher(tail).matches()) && HttpMethod.POST.equals(method)) {
            // A namespace moved onto the directory of a table would give its new tables that table's files.
            guardLocations(parse(body), null);
            return List.of();
        }
        throw new ForbiddenException("This request is not relayed to a run while the reads of the lake are governed");
    }

    /** The commit that writes a table which must not exist yet. */
    private static boolean creates(JsonNode commit) {
        for (JsonNode requirement : commit.path("requirements")) {
            if ("assert-create".equals(requirement.path("type").asString(""))) {
                return true;
            }
        }
        return false;
    }

    private static List<Asked> tables(String namespace, String namespaceSegment, String tableSegment, boolean record,
                                      boolean creation) {
        own(namespace, decoded(namespaceSegment));
        Set<String> names = new LinkedHashSet<>();
        // Iceberg reads "+" as a space, a URI path does not: both tables are asked about, whichever the catalog means.
        for (String name : decoded(tableSegment)) {
            names.add(name);
        }
        return names.stream().map(n -> new Asked(n, record, creation)).toList();
    }

    private static Set<String> decoded(String segment) {
        try {
            Set<String> out = new LinkedHashSet<>();
            out.add(URLDecoder.decode(segment, StandardCharsets.UTF_8));
            out.add(UriUtils.decode(segment, StandardCharsets.UTF_8));
            return out;
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("Malformed path");
        }
    }

    private static void own(String namespace, Set<String> asked) {
        if (!asked.equals(Set.of(namespace))) {
            throw new ForbiddenException("Only the tables of %s are relayed to a run while the reads of the lake are governed", namespace);
        }
    }

    private static Asked identified(String namespace, JsonNode identifier, boolean creation) {
        JsonNode levels = identifier.path("namespace");
        own(namespace, levels.size() == 1 ? Set.of(levels.get(0).asString("")) : Set.of());
        return new Asked(name(identifier.path("name")), false, creation);
    }

    private static String name(JsonNode name) {
        if (!name.isString() || name.asString().isEmpty()) {
            throw new BadRequestException("A table name is required");
        }
        return name.asString();
    }

    private static JsonNode parse(byte[] body) {
        try {
            JsonNode node = JSON.readTree(body);
            if (!node.isObject()) {
                throw new BadRequestException("A JSON object is expected");
            }
            return node;
        } catch (tools.jackson.core.JacksonException e) {
            throw new BadRequestException("Malformed request body");
        }
    }

    /**
     * No body may point the catalog at another directory than {@code own} (none at all when it is {@code null}): the catalog
     * hands out credentials for the locations a table declares, so declaring another table's would open its files.
     */
    static void guardLocations(JsonNode node, String own) {
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> field : node.properties()) {
                String key = field.getKey();
                if (("location".equals(key) || "metadata-location".equals(key) || IcebergRestHandler.LOCATION_PROPERTIES.contains(key))
                        && !field.getValue().isNull()) {
                    within(own, field.getValue().asString(""));
                }
                guardLocations(field.getValue(), own);
            }
        } else if (node.isArray()) {
            node.forEach(child -> guardLocations(child, own));
        }
    }

    /** {@code location} is the directory {@code own} or under it. */
    static void within(String own, String location) {
        String normalized = location.replaceFirst("^s3a?://", "s3://");
        boolean under = own != null && (normalized.equals(own) || normalized.startsWith(own + "/"));
        // No "." nor ".." nor empty segment after the scheme.
        boolean plain = !Pattern.compile("(^|/)\\.\\.?(/|$)|//").matcher(normalized.replaceFirst("^s3://", "")).find();
        if (!under || !plain) {
            throw new ForbiddenException("Location %s is not accepted while the reads of the lake are governed: a table keeps its "
                    + "files in its own directory", location);
        }
    }
}
