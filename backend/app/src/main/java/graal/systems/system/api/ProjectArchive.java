package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.ProjectBundle;
import graal.systems.system.ReferenceText;
import graal.systems.system.StandardErrorCodes;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.util.DefaultIndenter;
import tools.jackson.core.util.DefaultPrettyPrinter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * A {@link ProjectBundle} as a zip of JSON files (ADR 0137), made to be read in a {@code git diff}: one file per object,
 * indented, no date inside, fixed entry dates.
 *
 * <p>What is received is hostile until proved otherwise: the number of entries, the size of each, the total once
 * inflated and the depth of the JSON are bounded while it is read, in memory; nothing is written to the disk.</p>
 */
final class ProjectArchive {

    static final String MANIFEST = "graal-project.json";
    private static final String README = "README.txt";
    private static final LocalDateTime ENTRY_DATE = LocalDateTime.of(1980, 1, 1, 0, 0);
    private static final int MAX_FILE_NAME = 80;
    private static final Pattern ITEM = Pattern.compile("(connections|jobs|workflows|triggers)/([A-Za-z0-9._-]{1,100})\\.json");
    private static final Set<String> FOLDERS = Set.of("connections/", "jobs/", "workflows/", "triggers/");

    /** @param maxTotalSize of everything once inflated */
    record Limits(int maxEntries, int maxEntrySize, int maxTotalSize, int maxDepth) {
    }

    private static final JsonMapper WRITER = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT)
            .defaultPrettyPrinter(new DefaultPrettyPrinter()
                    .withObjectIndenter(new DefaultIndenter("  ", "\n"))
                    .withArrayIndenter(new DefaultIndenter("  ", "\n")))
            .build();

    private ProjectArchive() {
    }

    // ---------------------------------------------------------------- write

    static String safeName(String name) {
        String safe = name.replaceAll("[^A-Za-z0-9._-]+", "-").replaceAll("^[.-]+|[.-]+$", "");
        if (safe.length() > MAX_FILE_NAME) {
            safe = safe.substring(0, MAX_FILE_NAME);
        }
        return safe.isEmpty() ? "unnamed" : safe;
    }

    private static String folder(ProjectBundle.Kind kind) {
        return kind.id() + "s/";
    }

    /** What the bundle cites and does not hold: what must exist where it is imported. */
    static List<String> requires(ProjectBundle bundle) {
        Set<String> inside = new LinkedHashSet<>();
        bundle.items().forEach(i -> inside.add(ReferenceText.token(new ProjectBundle.Reference(i.kind().id(), i.name()))));
        Set<String> requires = new TreeSet<>();
        bundle.items().forEach(i -> i.cites().forEach(r -> requires.add(ReferenceText.token(r))));
        requires.removeAll(inside);
        requires.remove("@{project:.}");
        requires.remove("@{tenant:.}");
        return List.copyOf(requires);
    }

    static Map<String, Integer> counts(ProjectBundle bundle) {
        Map<String, Integer> counts = new TreeMap<>();
        bundle.items().forEach(i -> counts.merge(i.kind().id(), 1, Integer::sum));
        return counts;
    }

    static byte[] write(ProjectBundle bundle, String platformVersion) {
        Map<String, byte[]> files = new TreeMap<>();
        // Two names may give one file name, also where the file system ignores the case.
        Set<String> taken = new LinkedHashSet<>();
        for (ProjectBundle.Item item : bundle.items()) {
            String base = folder(item.kind()) + safeName(item.name());
            String path = base;
            for (int n = 2; !taken.add(path.toLowerCase(Locale.ROOT)); n++) {
                path = base + '-' + n;
            }
            files.put(path + ".json", json(item.body()));
        }
        ObjectNode manifest = WRITER.createObjectNode();
        manifest.put("format", bundle.format());
        manifest.put("platform_version", platformVersion);
        manifest.set("project", bundle.project());
        manifest.set("counts", WRITER.valueToTree(counts(bundle)));
        manifest.set("left_out", WRITER.valueToTree(new TreeMap<>(bundle.leftOut())));
        ArrayNode requires = manifest.putArray("requires");
        requires(bundle).forEach(requires::add);
        files.put(MANIFEST, json(manifest));
        files.put(README, readme(bundle).getBytes(StandardCharsets.UTF_8));

        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, byte[]> file : files.entrySet()) {
                ZipEntry entry = new ZipEntry(file.getKey());
                entry.setTimeLocal(ENTRY_DATE);
                zip.putNextEntry(entry);
                zip.write(file.getValue());
                zip.closeEntry();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    private static byte[] json(JsonNode node) {
        return (WRITER.writeValueAsString(node) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    private static String readme(ProjectBundle bundle) {
        StringBuilder out = new StringBuilder("""
                The definitions of a project: connections, jobs, workflows and triggers, one JSON file each.

                Import it into a project: in the console, the settings of the project; or
                POST /api/v1/projects/{projectId}/imports/project with this zip as the body. Without
                dry_run=false nothing is written: the answer says what would be created, changed and missing.

                @{kind:name} stands for an object of the platform, found by its name where it is imported.

                No secret value is in these files. But a password typed in clear is there as it was typed, wherever
                it is: a script, an argument, an environment variable, a setting of the job, the address, the
                parameters, a header or the body of an HTTP step. Read the files before you share them.
                A webhook trigger gets a new signing secret where it is created: rotate it to read it.
                """);
        out.append("\nWhat must exist where it is imported:\n");
        List<String> requires = requires(bundle);
        requires.forEach(r -> out.append("  ").append(r).append('\n'));
        if (requires.isEmpty()) {
            out.append("  nothing\n");
        }
        out.append("\nWhat the project holds and this archive does not:\n");
        new TreeMap<>(bundle.leftOut()).forEach((kind, total) -> out.append("  ").append(kind).append(": ").append(total).append('\n'));
        if (bundle.leftOut().isEmpty()) {
            out.append("  nothing\n");
        }
        return out.toString();
    }

    // ---------------------------------------------------------------- read

    private static RuntimeException invalid(String message) {
        return StandardErrorCodes.PROJECT_IMPORT_INVALID.wrapAsException(message);
    }

    static ProjectBundle read(byte[] archive, Limits limits) {
        Map<String, byte[]> files = unzip(archive, limits);
        byte[] manifestBytes = files.remove(MANIFEST);
        if (manifestBytes == null) {
            throw invalid("no " + MANIFEST + " at the root of the zip");
        }
        files.remove(README);
        JsonMapper reader = JsonMapper.builder(JsonFactory.builder()
                        .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(limits.maxDepth()).build())
                        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                        .build())
                .build();
        JsonNode manifest = parse(reader, MANIFEST, manifestBytes);
        List<ProjectBundle.Item> items = new ArrayList<>();
        for (Map.Entry<String, byte[]> file : files.entrySet()) {
            String path = file.getKey();
            var matcher = ITEM.matcher(path);
            if (!matcher.matches()) {
                throw invalid("unexpected file " + path);
            }
            ProjectBundle.Kind kind = ProjectBundle.Kind.valueOf(matcher.group(1).substring(0, matcher.group(1).length() - 1).toUpperCase(Locale.ROOT));
            JsonNode body = parse(reader, path, file.getValue());
            String name = body.path("name").asString("");
            if (name.isBlank()) {
                throw invalid(path + ": no name");
            }
            String expected = safeName(name);
            String found = matcher.group(2);
            if (!found.equalsIgnoreCase(expected) && !found.matches("(?i)" + Pattern.quote(expected) + "-[0-9]{1,4}")) {
                throw invalid(path + ": the file is not named after what it holds (expected " + expected + ".json)");
            }
            items.add(new ProjectBundle.Item(kind, name, body, cites(path, body)));
        }
        Map<String, Integer> leftOut = new LinkedHashMap<>();
        manifest.path("left_out").properties().forEach(e -> leftOut.put(e.getKey(), e.getValue().asInt(0)));
        return new ProjectBundle(manifest.path("format").asString(""), manifest.path("project"), items, leftOut);
    }

    private static List<ProjectBundle.Reference> cites(String path, JsonNode body) {
        List<ProjectBundle.Reference> cites = new ArrayList<>();
        // The name and the type of the object itself are not references, whatever they look like.
        body.properties().stream()
                .filter(e -> !"name".equals(e.getKey()) && !"type".equals(e.getKey()))
                .forEach(e -> collect(path, e.getValue(), cites));
        return cites;
    }

    private static void collect(String path, JsonNode node, List<ProjectBundle.Reference> cites) {
        if (node.isString()) {
            try {
                ReferenceText.read(node.asString(), r -> {
                    cites.add(r);
                    return "";
                });
            } catch (IllegalArgumentException e) {
                throw invalid(path + ": " + e.getMessage());
            }
        } else if (node.isContainer()) {
            node.forEach(n -> collect(path, n, cites));
        }
    }

    private static JsonNode parse(JsonMapper reader, String path, byte[] content) {
        try {
            JsonNode node = reader.readTree(content);
            if (node == null || !node.isObject()) {
                throw invalid(path + ": not a JSON object");
            }
            return node;
        } catch (JacksonException e) {
            throw invalid(path + ": not readable JSON: " + e.getOriginalMessage());
        }
    }

    private static Map<String, byte[]> unzip(byte[] archive, Limits limits) {
        Map<String, byte[]> files = new LinkedHashMap<>();
        Set<String> names = new LinkedHashSet<>();
        long total = 0;
        int entries = 0;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(archive), StandardCharsets.UTF_8)) {
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if (++entries > limits.maxEntries()) {
                    throw invalid("more than " + limits.maxEntries() + " files");
                }
                String name = entry.getName();
                if (!names.add(name)) {
                    throw invalid(name + " is there twice");
                }
                boolean folder = entry.isDirectory() && FOLDERS.contains(name);
                if (!folder && !MANIFEST.equals(name) && !README.equals(name) && !ITEM.matcher(name).matches()) {
                    throw invalid("unexpected file " + name);
                }
                byte[] content = zip.readNBytes(limits.maxEntrySize() + 1);
                if (content.length > limits.maxEntrySize()) {
                    throw invalid(name + " is larger than " + limits.maxEntrySize() + " bytes");
                }
                total += content.length;
                if (total > limits.maxTotalSize()) {
                    throw invalid("the content is larger than " + limits.maxTotalSize() + " bytes");
                }
                if (!folder) {
                    files.put(name, content);
                }
            }
        } catch (IOException | IllegalArgumentException e) {
            throw invalid("not a readable zip");
        }
        if (entries == 0) {
            throw invalid("not a zip, or an empty one");
        }
        return files;
    }
}
