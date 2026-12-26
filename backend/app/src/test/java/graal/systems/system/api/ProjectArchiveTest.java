// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.api;

import graal.systems.system.ProjectBundle;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** ADR 0137: what is written is the same twice; what is received is bounded and refused when it lies. */
class ProjectArchiveTest {

    private static final ProjectArchive.Limits LIMITS = new ProjectArchive.Limits(100, 10_000, 40_000, 32, 50);
    private static final String MANIFEST = "{\"format\":\"graal.project/1\",\"project\":{\"name\":\"p\"}}";

    private final JsonMapper json = JsonMapper.builder().build();

    private ProjectBundle.Item item(ProjectBundle.Kind kind, String name) {
        ObjectNode body = this.json.createObjectNode();
        body.put("name", name);
        return new ProjectBundle.Item(kind, name, body, List.of());
    }

    private static byte[] zip(Map<String, String> entries) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (Map.Entry<String, String> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }

    private static Map<String, String> with(String path, String content) {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("graal-project.json", MANIFEST);
        entries.put(path, content);
        return entries;
    }

    private static void refused(byte[] archive, ProjectArchive.Limits limits, String why) {
        assertThatThrownBy(() -> ProjectArchive.read(archive, limits)).hasMessageContaining(why);
    }

    private static void refused(Map<String, String> entries, String why) throws IOException {
        refused(zip(entries), LIMITS, why);
    }

    @Test
    @DisplayName("the same bundle gives the same bytes, and is read back as written")
    void deterministicAndReadBack() {
        List<ProjectBundle.Item> items = List.of(item(ProjectBundle.Kind.JOB, "Load / Orders"), item(ProjectBundle.Kind.JOB, "load-orders"),
                item(ProjectBundle.Kind.JOB, "été"), item(ProjectBundle.Kind.CONNECTION, "../../etc"));
        ProjectBundle bundle = new ProjectBundle(ProjectBundle.FORMAT, this.json.createObjectNode().put("name", "p"), items, Map.of("run", 3));
        byte[] first = ProjectArchive.write(bundle, "1.0");
        assertThat(ProjectArchive.write(bundle, "1.0")).isEqualTo(first);
        List<String> paths = new ArrayList<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(first))) {
            for (ZipEntry entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                paths.add(entry.getName());
            }
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        assertThat(paths).contains("graal-project.json", "README.txt", "jobs/Load-Orders.json", "jobs/load-orders-2.json", "connections/etc.json", "jobs/ete.json")
                .allMatch(p -> !p.contains("..") && !p.startsWith("/"));
        ProjectBundle read = ProjectArchive.read(first, LIMITS);
        assertThat(read.items()).extracting(ProjectBundle.Item::name).containsExactlyInAnyOrder("Load / Orders", "load-orders", "été", "../../etc");
        assertThat(read.leftOut()).containsEntry("run", 3);
    }

    @Test
    @DisplayName("too many files, a file or a total too large once inflated, JSON too deep: refused while reading")
    void bounded() throws IOException {
        Map<String, String> many = with("jobs/a.json", "{\"name\":\"a\"}");
        for (int n = 0; n < 100_000; n++) {
            many.put("jobs/j" + n + ".json", "{}");
        }
        refused(many, "more than 100 files");
        // A bomb: one file of 50 MB of blanks, a few kilobytes compressed.
        byte[] bomb = zip(with("jobs/a.json", "{\"name\":\"a\"" + " ".repeat(50_000_000) + "}"));
        assertThat(bomb.length).isLessThan(200_000);
        refused(bomb, LIMITS, "jobs/a.json is larger than");
        Map<String, String> total = with("jobs/a.json", "{\"name\":\"a\"}");
        for (int n = 0; n < 6; n++) {
            total.put("jobs/big" + n + ".json", "{\"name\":\"big" + n + "\",\"x\":\"" + "y".repeat(9_000) + "\"}");
        }
        refused(total, "the content is larger than");
        refused(with("jobs/a.json", "{\"name\":\"a\",\"x\":" + "[".repeat(4_000) + "]".repeat(4_000) + "}"), "not readable JSON");
        // In two files: the bound is on the archive.
        Map<String, String> references = with("jobs/a.json", "{\"name\":\"a\",\"x\":\"" + "@{job:x}".repeat(25) + "\"}");
        references.put("jobs/b.json", "{\"name\":\"b\",\"x\":\"" + "@{job:x}".repeat(25) + "\"}");
        assertThat(ProjectArchive.read(zip(references), LIMITS).items()).hasSize(2);
        references.put("jobs/c.json", "{\"name\":\"c\",\"x\":\"@{job:x}\"}");
        refused(references, "more than 50 references");
        // A key can cite as a value does, at any depth.
        StringBuilder env = new StringBuilder();
        for (int n = 0; n < 50; n++) {
            env.append(n == 0 ? "" : ",").append("\"@{secret:s").append(n).append("}\":\"\"");
        }
        assertThat(ProjectArchive.read(zip(with("jobs/a.json", "{\"name\":\"a\",\"options\":{\"env\":{" + env + "}}}")), LIMITS)
                .items().getFirst().cites()).hasSize(50).contains(new ProjectBundle.Reference("secret", "s49"));
        refused(with("jobs/a.json", "{\"name\":\"a\",\"options\":{\"env\":{" + env + ",\"@{secret:one-more}\":\"\"}}}"), "more than 50 references");
        refused(with("jobs/a.json", "{\"name\":\"a\",\"options\":[{" + env + "}],\"@{secret:one-more}\":\"\"}"), "more than 50 references");
        refused(with("jobs/a.json", "{\"name\":\"a\",\"options\":{\"@{secret:open\":1}}"), "jobs/a.json: unterminated reference");
    }

    @Test
    @DisplayName("a name the platform cannot keep is refused before it is cleaned, which takes quadratic time")
    void longNames() throws IOException {
        // 255 characters, two units each: what a column of 255 takes.
        String longest = "\uD83D\uDE00".repeat(254) + "a";
        assertThat(ProjectArchive.read(zip(with("jobs/a.json", "{\"name\":\"" + longest + "\"}")), LIMITS).items()).hasSize(1);
        refused(with("jobs/a.json", "{\"name\":\"" + longest + "b\"}"), "jobs/a.json: the name is longer than 255 characters");
        byte[] hostile = zip(with("jobs/a.json", "{\"name\":\"a" + ".".repeat(60_000) + "x\"}"));
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> refused(hostile, new ProjectArchive.Limits(10, 100_000, 100_000, 32, 50),
                "the name is longer than 255 characters"));
    }

    @Test
    @DisplayName("a file name keeps the letter of an accented one")
    void accents() {
        assertThat(ProjectArchive.safeName("Entrepôt du commerce — été")).isEqualTo("Entrepot-du-commerce-ete");
        assertThat(ProjectArchive.safeName("日本")).isEqualTo("unnamed");
    }

    @Test
    @DisplayName("a path outside the layout, twice the same name, a duplicate key, a lying file name: refused")
    void lies() throws IOException {
        for (String path : List.of("../evil.json", "jobs/../../evil.json", "/etc/passwd", "jobs/a/b.json", "libraries/a.json", "jobs\\a.json")) {
            refused(with(path, "{\"name\":\"a\"}"), "unexpected file");
        }
        refused(with("jobs/b.json", "{\"name\":\"a\"}"), "not named after what it holds");
        refused(with("jobs/a.json", "{\"name\":\"a\",\"name\":\"b\"}"), "not readable JSON");
        refused(with("jobs/a.json", "{}"), "no name");
        refused(with("jobs/a.json", "[1]"), "not a JSON object");
        refused(with("jobs/a.json", "{\"name\":\"a\",\"x\":\"@{job:}\"}"), "jobs/a.json");
        refused(zip(Map.of("jobs/a.json", "{\"name\":\"a\"}")), LIMITS, "no graal-project.json");
        refused(new byte[]{1, 2, 3}, LIMITS, "not a zip");
        // Two entries of the same name can not be written by ZipOutputStream: the name is patched in the bytes.
        Map<String, String> twice = with("jobs/aa.json", "{\"name\":\"aa\"}");
        twice.put("jobs/ab.json", "{\"name\":\"ab\"}");
        byte[] bytes = new String(zip(twice), StandardCharsets.ISO_8859_1).replace("jobs/ab.json", "jobs/aa.json").getBytes(StandardCharsets.ISO_8859_1);
        refused(bytes, LIMITS, "is there twice");
    }
}
