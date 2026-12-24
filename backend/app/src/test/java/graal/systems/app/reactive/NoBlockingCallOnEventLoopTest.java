package graal.systems.app.reactive;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * No <strong>blocking</strong> call runs on an event loop.
 *
 * <h2>The hole this test closes</h2>
 *
 * <p>{@code Mono.fromCallable(…)} runs its body <strong>on the thread that subscribes</strong>. In
 * WebFlux that thread is an event loop — {@code reactor-http-nio-*} for the server,
 * {@code reactor-tcp-nio-*} for the R2DBC connection as soon as the chain comes down from a SQL query.
 * Putting a Feign client, a Kubernetes client or the Keycloak admin there does not slow down one call: it
 * stops everything that loop serves.</p>
 *
 * <p>And graal is a <strong>monolith</strong>: until workstream C6, the 57 Feign clients targeted
 * loopback ({@code feign-loopback.yml}). Blocking the loop therefore prevented the process from serving
 * the request it was waiting for <strong>from itself</strong>. Measured on 2026-09-27 under the load of
 * the live Playwright suite, before the fix:</p>
 *
 * <pre>
 * feign.RetryableException: Read timed out executing
 *     GET http://localhost:8080/api/v1/remote/users/00000000-0000-4000-8000-000000000001
 *   on thread [reactor-tcp-nio-15]
 * </pre>
 *
 * <p><strong>83 sites</strong> in <strong>38 files</strong> were in this situation. The same
 * request sent from outside at the same moment returned <strong>200 in 70 ms</strong>: the defect
 * only exists under concurrency, and it shows up as an empty screen — the console rendered its
 * {@code <h1>} and nothing below, with no error message. Four checks of the live suite failed
 * because of it, including the login of act 2.</p>
 *
 * <h2>Why read the source</h2>
 *
 * <p>Because the fault is <strong>invisible when a unit test runs</strong>: a test that
 * calls the adapter subscribes from its own thread (JUnit's, which is allowed to block) and
 * goes green. It takes concurrency <em>and</em> an event loop to see it, that is,
 * the whole application under load. A rule that fits in one sentence — "a blocking body runs on
 * {@code boundedElastic}" — is therefore checked where it is written.</p>
 *
 * @see graal.systems.core.reactive.Blocking
 */
class NoBlockingCallOnEventLoopTest {

    /** The root of {@code backend/}, from the {@code app} module. */
    private static final Path BACKEND = Path.of(System.getProperty("rootroot.basedir", ".."));

    /**
     * A {@code Mono.fromCallable(} whose body calls a client — the field name ends with
     * {@code Client} or {@code ApiClient}, the convention of the 57 generated clients and of the
     * {@code Remote*} adapters — or a sender ({@code Sender}), such as the {@code JavaMailSender} of
     * {@code SimpleMailMessageChannelAdapterImpl}: its {@code send} waits for the SMTP server, and
     * since C6 the notification bridges call it from their caller's thread.
     */
    private static final Pattern CLIENT_CALL =
            Pattern.compile("this\\.\\w*(([Aa]pi)?[Cc]lient|[Ss]ender)\\b");

    /**
     * The exceptions, named one by one and justified. An empty list would look nicer and
     * would lie: {@code KubernetesUtils} and two others already carry their {@code subscribeOn} by
     * hand, upstream of a chain longer than the window this test looks at.
     */
    private static final List<String> TOLERATED = List.of();

    @Test
    @DisplayName("no Mono.fromCallable carries a client call without subscribeOn")
    void everyBlockingCallLeavesTheEventLoop() throws IOException {
        List<String> faults = new ArrayList<>();
        List<Path> sources = mainSources();

        assertThat(sources)
                .as("the sweep must see the sources — otherwise this test is green without reading anything")
                .hasSizeGreaterThan(500);

        for (Path source : sources) {
            String[] lines = Files.readString(source, StandardCharsets.UTF_8).split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                if (!lines[i].contains("Mono.fromCallable(")) {
                    continue;
                }
                String body = window(lines, i, i + 9);
                Matcher client = CLIENT_CALL.matcher(body);
                boolean blocking = client.find() || body.contains("Client.");
                // `subscribeOn` may be placed BEFORE (a chain that starts higher up) or after.
                boolean leavesTheLoop = window(lines, i - 2, i + 14).contains("subscribeOn");
                if (blocking && !leavesTheLoop) {
                    String fault = BACKEND.toAbsolutePath().normalize()
                            .relativize(source.toAbsolutePath().normalize()) + ":" + (i + 1);
                    if (!TOLERATED.contains(fault)) {
                        faults.add(fault);
                    }
                }
            }
        }

        assertThat(faults)
                .as("blocking call on the event loop — use Blocking.call(…) "
                        + "(graal.systems.core.reactive.Blocking), which subscribes on boundedElastic")
                .isEmpty();
    }

    @Test
    @DisplayName("Blocking.call is indeed used — the fix has not been silently undone")
    void theHelperIsActuallyUsed() throws IOException {
        long sites = 0;
        for (Path source : mainSources()) {
            String text = Files.readString(source, StandardCharsets.UTF_8);
            sites += text.split("Blocking\\.call\\(", -1).length - 1L;
            sites += text.split("Blocking\\.callMany\\(", -1).length - 1L;
        }
        // 84 at 69f4023 (2026-09-27). We check a floor and not equality: adding a
        // blocking adapter is normal, undoing the fix is not.
        // Workstream C3 (dead code): 64 after removing the eight remote-tenant-registry (17 sites),
        // RemoteRbacServiceImpl (2) and cleaning up the KServe InferenceService code of
        // KubernetesUtils (1). Those sites go with the code they protected, it is not an
        // undone fix: the floor drops by as much (80 - 20), no more.
        // Workstream C6 (in-process bridges): 15 after deleting the 14 remote-* modules, which carried
        // 49 of them (one in commented-out code). What they protected — a BLOCKING Feign call
        // to itself — became an in-memory call to a reactive port: there is nothing left
        // to offload. Same rule as in C3: the floor drops by as much (60 - 49), no more.
        // C6 review fix: 16, the SMTP send of SimpleMailMessageChannelAdapterImpl now goes through
        // Blocking.call too. The floor stays at 11: one more site does not lower it.
        assertThat(sites).as("sites going through Blocking.call / Blocking.callMany").isGreaterThanOrEqualTo(11);
    }

    /**
     * The in-process bridges ({@code graal.systems.app.bridge}) are called from the security
     * chain, hence from the event loop, on EVERY authenticated request: they must carry
     * nothing blocking. No operator that waits ({@code block}, {@code toFuture().get},
     * {@code Thread.sleep}), and no {@code fromCallable}, which would run on the subscribing thread.
     * Complements the tests of the bridges themselves, which subscribe from a Reactor {@code parallel}
     * thread: there, a {@code block()} throws {@code IllegalStateException}.
     */
    @Test
    @DisplayName("the in-process bridges carry no blocking call")
    void theBridgesNeverBlock() throws IOException {
        // The bridges' package, found by its PACKAGE PATH and not by that of the Maven module
        // ("app/src/main/java/..." before C7): the merge of the poms (C8) must not be able to
        // move it without this test seeing it.
        List<String> faults = new ArrayList<>();
        Pattern blocking = Pattern.compile("\\.block(First|Last)?\\(|\\.toFuture\\(\\)\\.get\\(|Thread\\.sleep\\(|fromCallable\\(");
        List<Path> sources = mainSources().stream()
                .filter(p -> p.getParent().toString().replace('\\', '/').endsWith("/src/main/java/graal/systems/app/bridge"))
                .toList();
        Path bridges = sources.isEmpty() ? BACKEND : sources.get(0).getParent();
        assertThat(sources).as("the bridges must be read").hasSizeGreaterThanOrEqualTo(7);
        for (Path source : sources) {
            String[] lines = Files.readString(source, StandardCharsets.UTF_8).split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i].trim();
                if (line.startsWith("*") || line.startsWith("//") || line.startsWith("/*")) {
                    continue;
                }
                if (blocking.matcher(lines[i]).find()) {
                    faults.add(bridges.relativize(source) + ":" + (i + 1) + "  " + line);
                }
            }
        }
        assertThat(faults).as("blocking call in an in-process bridge").isEmpty();
    }

    private static String window(String[] lines, int start, int end) {
        return String.join("\n", List.of(lines).subList(Math.max(0, start), Math.min(lines.length, end)));
    }

    private static List<Path> mainSources() throws IOException {
        try (Stream<Path> tree = Files.walk(BACKEND)) {
            return tree
                    .filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> p.toString().contains("/src/main/java/"))
                    // `target/` contains the 57 GENERATED clients: reading them would fail this test
                    // on code that nobody writes, and that is not in git.
                    .filter(p -> !p.toString().contains("/target/"))
                    .toList();
        }
    }
}
