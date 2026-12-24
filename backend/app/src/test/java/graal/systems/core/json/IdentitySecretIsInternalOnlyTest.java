// SPDX-License-Identifier: Apache-2.0
package graal.systems.core.json;

import graal.systems.core.Identity;
import graal.systems.core.Views;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0015: an Identity's secret — an MCP agent's password — only comes out in the
 * {@code Internal} view. And the trap that made this check necessary twice.
 */
class IdentitySecretIsInternalOnlyTest {

    private static Identity identity() {
        Identity identity = new Identity();
        identity.setId("c007347b");
        identity.setName("agent-mcp");
        identity.setSecret("the-agent-secret");
        return identity;
    }

    private static JsonMapper mapper() {
        JsonMapper.Builder builder = JsonMapper.builder();
        SharedJacksonConfigurer.configure(builder);
        return builder.build();
    }

    @Test
    void the_public_view_masks_the_secret_the_internal_view_returns_it() {
        JsonMapper mapper = mapper();
        assertThat(mapper.writerWithView(Views.Public.class).writeValueAsString(identity()))
                .contains("agent-mcp").doesNotContain("the-agent-secret");
        assertThat(mapper.writerWithView(Views.Internal.class).writeValueAsString(identity()))
                .contains("the-agent-secret");
    }

    /**
     * The nine modules each call {@code SharedJacksonConfigurer.configure} before adding
     * their mixins: the configurator therefore goes over the same builder several times. It must
     * be idempotent, otherwise the protection depends on the order of the beans.
     */
    @Test
    void the_configurer_is_idempotent() {
        JsonMapper.Builder builder = JsonMapper.builder();
        SharedJacksonConfigurer.configure(builder);
        SharedJacksonConfigurer.configure(builder);
        assertThat(builder.build().writerWithView(Views.Public.class).writeValueAsString(identity()))
                .doesNotContain("the-agent-secret");
    }

    /**
     * <strong>The trap, measured on 2026-09-26.</strong> The same annotation had first been placed
     * in a second mixin, on the {@code iam/api} side. It was true in unit tests and FALSE in
     * the application: {@code addMixIn} REPLACES the association for a class, and since each
     * module calls {@code SharedJacksonConfigurer} again, the {@code shared/core} mixin took
     * over again as soon as another module was configured after {@code iam}. The secret came out in the
     * Public view on {@code GET /identities/{id}}.
     *
     * <p>This test therefore refuses a second {@code addMixIn(Identity.class, …)} appearing elsewhere
     * in the repository: there is only one place for this decision.</p>
     */
    @Test
    void a_single_mixin_for_Identity_in_the_whole_repo() throws IOException {
        // user.dir = the module's directory (shared/core); we walk up to backend/, recognized
        // by its ENV.md — the same way of locating as LiquibaseNeverDropsFirstTest.
        Path backend = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (backend != null && !Files.exists(backend.resolve("ENV.md"))) {
            backend = backend.getParent();
        }
        assertThat(backend).as("root of backend/ not found (marker: ENV.md)").isNotNull();

        List<Path> offenders;
        try (Stream<Path> files = Files.walk(backend)) {
            offenders = files
                    .filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !p.toString().contains("/target/"))
                    // This very file carries the pattern in its own filter: it excludes itself.
                    .filter(p -> !p.getFileName().toString().equals("IdentitySecretIsInternalOnlyTest.java"))
                    .filter(p -> containsValue(p, "builder.addMixIn(Identity.class"))
                    .toList();
        }
        assertThat(offenders)
                .as("a single addMixIn(Identity.class, …), in SharedJacksonConfigurer — read the javadoc of this test")
                .hasSize(1);
        assertThat(offenders.get(0).getFileName().toString()).isEqualTo("SharedJacksonConfigurer.java");
    }

    private static boolean containsValue(Path sourceFile, String pattern) {
        try {
            return Files.readString(sourceFile).contains(pattern);
        } catch (IOException e) {
            return false;
        }
    }
}
