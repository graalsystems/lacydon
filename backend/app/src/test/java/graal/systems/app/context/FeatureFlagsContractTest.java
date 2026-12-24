package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.Guard;
import graal.systems.app.GraalApplication;
import graal.systems.app.disabled.DisabledModulePorts;
import graal.systems.app.modules.CatalogModule;
import graal.systems.app.modules.EngagementModule;
import graal.systems.app.modules.IdentityModule;
import graal.systems.app.modules.IntelligenceModule;
import graal.systems.app.modules.PlatformCoreModule;
import graal.systems.app.modules.WorkloadsModule;
import graal.systems.core.FeatureDisabledException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.WebClient;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.web.reactive.function.BodyInserters;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * <strong>Each {@code graal.<service>.<module>.enabled=false} flag</strong>, one by one, in
 * the real {@code graal-api}: what it really disables, and what the operation it disables answers.
 * Workstream C7 of the 2026-09-27 review ("flag set to false -> 501", for each flag).
 *
 * <h2>The promise</h2>
 * <p>Rule 2 of {@code CLAUDE.md} and javadoc of the {@code *Module} classes: "setting the property to
 * {@code false} removes the configuration from the context; a route whose adapter is missing
 * answers 501 {@code feature_disabled}, never 404". For a flag, that makes three things to
 * check: the context STARTS, the configuration imported by the flag is ABSENT, and
 * the operation it served answers 501.</p>
 *
 * <h2>What is measured, flag by flag</h2>
 * <p>One full context per flag (through {@link GraalApplication#application()}, hence like
 * {@code main}), on the already migrated database of {@link FullContext} (Liquibase disabled to go fast:
 * about 3 s per context), then a normalized observation:</p>
 * <ul>
 *   <li>{@code SECURITY BREACH: <detail>}: whatever the flag, a context that starts must
 *       refuse an anonymous request (401), show nothing to a user without assignment, and
 *       nothing of tenant B to a token of realm A ({@link #security}). Never expected;</li>
 *   <li>{@code 501 <operation> (<function>)}: the promise is kept; the function is the one
 *       named by the response (the disabled flag, or the {@code operationId} when the contract
 *       fallback answers);</li>
 *   <li>{@code 501 port <Port> (<function>)}: the port of the disabled module answers
 *       {@code feature_disabled}, for flags of which no operation reaches the port in this
 *       harness without external system ({@link #callPort});</li>
 *   <li>{@code does not start}: another module requires a bean that only this flag provides (the
 *       first missing type is logged);</li>
 *   <li>{@code spillover: <configuration>}: the configuration is still there, brought by the
 *       scan of another module — the flag disables nothing;</li>
 *   <li>{@code off, anonymous 401}: the context starts without the configuration, and no operation
 *       is attached to it (foundation flag, see the expected values file);</li>
 *   <li>{@code off, <operation> -> <status>}: disabled, and the operation answers that status — a deviation,
 *       EXCEPT for an ancillary function whose removal must break nothing (the line says so).</li>
 * </ul>
 *
 * <h2>The deviations are frozen</h2>
 * <p>The expected observation of each flag is in {@value #EXPECTED}. Any difference makes
 * the case fail: a regression (a flag that no longer gives its 501) as well as an improvement
 * (a fixed deviation, whose line must then be updated).</p>
 */
@Guard
class FeatureFlagsContractTest {

    static final String EXPECTED = "src/test/resources/flags/flags.tsv";

    /** Prefix of the "operation" column: call the port itself ({@link #callPort}). */
    static final String PORT = "port ";

    private static final List<Class<?>> MODULES = List.of(
            PlatformCoreModule.class, IdentityModule.class, WorkloadsModule.class, CatalogModule.class, EngagementModule.class,
            IntelligenceModule.class);

    private static Map<String, Expected> expectations;

    /** A line of {@value #EXPECTED}: the operation to call ({@code null}: none) and the expected observation. */
    record Expected(String flag, String operation, String observation) {
    }

    @BeforeAll
    static void database() throws IOException {
        FullContext.migrate();
        FullContext.seedTwoTenants();
        expectations = readExpectations();
    }

    /** The flags, read from the {@code *Module} classes themselves: none can be forgotten. */
    static Map<String, List<Class<?>>> flags() {
        Map<String, List<Class<?>>> flags = new TreeMap<>();
        for (Class<?> module : MODULES) {
            for (Class<?> inner : module.getDeclaredClasses()) {
                ConditionalOnProperty condition = inner.getAnnotation(ConditionalOnProperty.class);
                graal.systems.app.modules.RuntimeFlag runtime = inner.getAnnotation(graal.systems.app.modules.RuntimeFlag.class);
                Import imports = inner.getAnnotation(Import.class);
                if (condition != null && imports != null) {
                    flags.computeIfAbsent(condition.name()[0], k -> new ArrayList<>()).addAll(List.of(imports.value()));
                }
                // Native workstream (ADR 0107): a flag DECIDED AT RUNTIME keeps its line and its observation.
                if (runtime != null && imports != null) {
                    flags.computeIfAbsent(runtime.value()[0], k -> new ArrayList<>()).addAll(List.of(imports.value()));
                }
            }
        }
        return flags;
    }

    static Stream<String> flagNames() {
        return flags().keySet().stream();
    }

    @Test
    @DisplayName("every flag of the *Module classes has an expected line, and every line a flag")
    void everyFlagIsListed() {
        assertThat(new TreeSet<>(expectations.keySet())).isEqualTo(new TreeSet<>(flags().keySet()));
        // 53 at C7 (64 before the eleven empty configurations were taken out of the flags): the reading
        // of the *Module classes works, and no flag disappeared without saying so.
        assertThat(flags()).as("flags of the five *Module classes").hasSizeGreaterThanOrEqualTo(53);
    }

    /**
     * A flag whose configuration defines NO bean disables nothing: no operation can
     * answer 501, it is a switch that lies. There were eleven (the nine
     * {@code ApiConfiguration}, {@code RbacSecurityConfiguration}, {@code RestApiSecurityConfig}),
     * imported without flag since C7. Read by the same analyzer as {@link DisabledModulePorts}.
     */
    @Test
    @DisplayName("every flag disables at least one bean (no empty configuration under a flag)")
    void everyFlagCutsSomething() {
        DisabledModulePorts probe = new DisabledModulePorts();
        probe.setEnvironment(new StandardEnvironment());
        probe.setResourceLoader(new DefaultResourceLoader());
        Map<String, List<String>> empty = new TreeMap<>();
        for (Map.Entry<String, List<Class<?>>> flag : flags().entrySet()) {
            List<String> beans = probe.provided(flag.getValue()).values().stream()
                    .filter(type -> !AnnotatedElementUtils.hasAnnotation(type, Configuration.class))
                    .map(Class::getName)
                    .toList();
            if (beans.isEmpty()) {
                empty.put(flag.getKey(), flag.getValue().stream().map(Class::getSimpleName).toList());
            }
        }
        assertThat(empty).as("flags whose configuration defines no bean").isEmpty();
    }

    @ParameterizedTest(name = "{0}=false")
    @MethodSource("flagNames")
    @DisplayName("flag set to false")
    void aDisabledFlag(String flag) {
        Expected expected = expectations.get(flag);
        assertThat(expected).as("line of %s for %s", EXPECTED, flag).isNotNull();
        String observed = observe(flag, flags().get(flag), expected.operation());
        System.out.printf("FeatureFlagsContractTest: %s=false -> %s%n", flag, observed);
        assertThat(observed).as("%s=false (expected in %s)", flag, EXPECTED).isEqualTo(expected.observation());
    }

    // --- observation ---------------------------------------------------------------------------

    static String observe(String flag, List<Class<?>> configurations, String operation) {
        List<String> args = new ArrayList<>();
        FullContext.properties().forEach((name, value) -> args.add("--" + name + "=" + value));
        args.add("--server.port=0");
        // The database is already migrated (FullContext.migrate): replaying Liquibase would only verify.
        args.add("--graal.liquibase.enabled=false");
        args.add("--spring.main.banner-mode=off");
        // IMMEDIATE shutdown, not graceful (2026-10-03). This test closes more than fifty contexts, and
        // Spring Boot 4.1.1's GracefulShutdown.abort() can loop forever: it reads
        // a non-null shutdownThread, then waits for shuttingDown to become true — but the shutdown thread,
        // finished in the meantime, has set it back to false in its finally and nobody will set it again. Measured:
        // a verify frozen for 4 h in context.close() (jstack: GracefulShutdown.sleep/abort, no live
        // shutdown thread). This test does not measure shutdown: immediate is enough and does not have the race.
        // Analysis and draft of the upstream ticket: docs/handoff/spring-boot-graceful-shutdown-abort.md.
        // server.shutdown=immediate now comes from FullContext.properties() (2026-11-03), for all
        // contexts of the harness. DO NOT repeat it here: an option repeated on the command line becomes
        // "immediate,immediate", and the conversion to Shutdown makes EVERY startup fail (measured:
        // 58 flags "does not start (IllegalArgumentException)", trial graal-api-trial-2qn2r).
        // More than fifty startups: the build log would keep thousands of INFO
        // lines. The root cause of a failure is in the observation.
        args.add("--logging.level.root=WARN");
        args.add("--logging.level.org.springframework.boot.SpringApplication=OFF");
        args.add("--logging.level.org.springframework.boot.diagnostics=OFF");
        // The recorded stubs (DisabledModulePorts): logged, for reading the report.
        args.add("--logging.level.graal.systems.app.disabled.DisabledModulePorts=INFO");
        args.add("--" + flag + "=false");

        ConfigurableApplicationContext context;
        try {
            context = GraalApplication.application().run(args.toArray(String[]::new));
        } catch (Throwable failure) {
            // The missing type is logged, not compared: it is the FIRST bean Spring does not
            // find, and that order changes as soon as a bean is added elsewhere (measured: it went
            // from TenantManagerInputPort to ActionManagerInputPort for graal.system.domain).
            System.out.printf("FeatureFlagsContractTest: %s=false -> does not start (%s)%n", flag, cause(failure));
            return "does not start";
        }
        try (context) {
            int port = ((WebServerApplicationContext) context).getWebServer().getPort();
            String breach = security(port);
            if (breach != null) {
                return "SECURITY BREACH: " + breach;
            }
            List<String> present = new ArrayList<>();
            // Decided at startup (@RuntimeFlag, ADR 0107): the gate REMOVES the definitions of the disabled flag, its
            // configuration must therefore be absent from the context, as when the condition was evaluated at build time.
            for (Class<?> configuration : configurations) {
                if (context.getBeanNamesForType(configuration).length > 0) {
                    present.add(configuration.getSimpleName());
                }
            }
            if (!present.isEmpty()) {
                return "spillover: " + String.join(", ", present);
            }
            if (operation == null) {
                return "off, anonymous 401";
            }
            if (operation.startsWith(PORT)) {
                return callPort(context, operation.substring(PORT.length()).trim());
            }
            return call(port, Operation.parse(operation));
        }
    }

    /**
     * What no flag must change, in EVERY context that starts. {@code null} if everything
     * holds, otherwise the first deviation:
     * <ul>
     *   <li>an anonymous request on a protected route answers 401;</li>
     *   <li>a user of A WITHOUT assignment does not read A's project (no 2xx, not its name);</li>
     *   <li>a token of realm A presented to tenant B reads nothing of B (no 2xx, not its name).</li>
     * </ul>
     * A refusal may come from a 501: a flag that disables the tenant domain also disables their
     * resolution. It is not a flaw — nothing gets out. The positive control (A's administrator
     * at A reads its project) is in {@code GraalApplicationContextTest}, with the default
     * flags: with a disabled domain, it does not have to pass.
     */
    static String security(int port) {
        int anonymous = exchange(port, "/api/v1/projects", null, null).getKey();
        if (anonymous != 401) {
            return "anonymous GET /projects -> " + anonymous;
        }
        var unassigned = exchange(port, "/api/v1/projects/c7-project-a",
                FullContext.userToken(FullContext.REALM_A, "sub-c"), FullContext.TENANT_A);
        if (is2xx(unassigned.getKey()) || unassigned.getValue().contains("Project A")) {
            return "token without an assignment -> " + unassigned.getKey();
        }
        var crossed = exchange(port, "/api/v1/projects/c7-project-b",
                FullContext.userToken(FullContext.REALM_A, "sub-a"), FullContext.TENANT_B);
        if (is2xx(crossed.getKey()) || crossed.getValue().contains("Project B")) {
            return "token of realm A at tenant B -> " + crossed.getKey();
        }
        return null;
    }

    private static boolean is2xx(int status) {
        return status >= 200 && status < 300;
    }

    private static Map.Entry<Integer, String> exchange(int port, String uri, String token, String tenant) {
        var request = WebClient.create("http://localhost:" + port).get().uri(uri).accept(MediaType.ALL);
        if (token != null) {
            request = request.header("Authorization", "Bearer " + token);
        }
        if (tenant != null) {
            request = request.header("X-Tenant", tenant);
        }
        var response = request
                .exchangeToMono(r -> r.bodyToMono(String.class).defaultIfEmpty("")
                        .map(body -> Map.entry(r.statusCode().value(), body)))
                .block(Duration.ofSeconds(30));
        return response == null ? Map.entry(-1, "") : response;
    }

    /**
     * An operation of column 2: {@code [A ]METHOD PATH[ | TYPE | BODY]}.
     * <ul>
     *   <li>{@code A }: under the identity of Alice, administrator of tenant A, at A (a USER
     *       token). Without it: the {@code platform-admin} machine token, at {@code graal-admin};</li>
     *   <li>{@code PATH}: absolute ({@code /api/v1/...}, {@code /push}, {@code /docs/...});</li>
     *   <li>{@code TYPE} and {@code BODY}: the body type and the body. For
     *       {@code multipart/form-data}, the body is {@code part=JSON content}.</li>
     * </ul>
     * The label (in the observation) is the part before the first {@code |}.
     */
    record Operation(String label, boolean alice, HttpMethod method, String path, String contentType, String body) {

        static Operation parse(String text) {
            String[] cells = text.split("\\s*\\|\\s*", 3);
            String label = cells[0].trim();
            String call = label;
            boolean alice = call.startsWith("A ");
            if (alice) {
                call = call.substring(2);
            }
            String[] words = call.split(" ", 2);
            return new Operation(label, alice, HttpMethod.valueOf(words[0]), words[1],
                    cells.length > 1 ? cells[1] : null, cells.length > 2 ? cells[2] : null);
        }
    }

    private static String call(int port, Operation operation) {
        var request = WebClient.create("http://localhost:" + port)
                .method(operation.method())
                .uri(operation.path())
                .accept(MediaType.ALL);
        if (operation.alice()) {
            request = request.header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                    .header("X-Tenant", FullContext.TENANT_A);
        } else {
            request = request.header("Authorization", "Bearer " + FullContext.platformAdminToken())
                    .header("X-Tenant", FullContext.ADMIN_TENANT);
        }
        WebClient.RequestHeadersSpec<?> ready = request;
        if (operation.contentType() != null) {
            MediaType type = MediaType.parseMediaType(operation.contentType());
            if (MediaType.MULTIPART_FORM_DATA.includes(type)) {
                String[] part = operation.body().split("=", 2);
                MultipartBodyBuilder parts = new MultipartBodyBuilder();
                parts.part(part[0], part[1].getBytes(StandardCharsets.UTF_8), MediaType.APPLICATION_JSON)
                        .filename(part[0] + ".json");
                ready = request.body(BodyInserters.fromMultipartData(parts.build()));
            } else {
                ready = request.contentType(type).bodyValue(operation.body());
            }
        }
        var response = ready
                .exchangeToMono(r -> r.bodyToMono(String.class).defaultIfEmpty("")
                        .map(body -> Map.entry(r.statusCode().value(), body)))
                .block(Duration.ofSeconds(30));
        if (response != null && response.getKey() == 501 && response.getValue().contains("\"" + FeatureDisabledException.CODE + "\"")) {
            return "501 " + operation.label() + " (" + feature(response.getValue()) + ")";
        }
        return "off, " + operation.label() + " -> " + (response == null ? "?" : response.getKey());
    }

    /** The function named by the 501 response: "The feature 'X' is not enabled…". */
    static String feature(String body) {
        Matcher matcher = FEATURE.matcher(body);
        return matcher.find() ? matcher.group(1) : "?";
    }

    private static final Pattern FEATURE = Pattern.compile("The feature '([^']+)' is not enabled");

    /**
     * The port itself, for a flag of which NO operation reaches the port in this harness without
     * an external system (the Keycloak administration API, the low-code service): each bean of the
     * port is called on a reactive method, and must return {@link FeatureDisabledException}. The
     * translation of that exception into 501 is proven by the other lines.
     */
    private static String callPort(ConfigurableApplicationContext context, String type) {
        Class<?> port;
        try {
            port = Class.forName(type);
        } catch (ClassNotFoundException e) {
            return "port not found: " + type;
        }
        Map<String, ?> beans = context.getBeansOfType(port);
        List<String> outcomes = new ArrayList<>();
        for (Object bean : beans.values()) {
            // By NAME: the order of getMethods() is not specified, and a port with a method that returns
            // Mono.empty() on purpose (a deletion with nothing to delete) gave a random verdict.
            Method[] methods = port.getMethods();
            Arrays.sort(methods, java.util.Comparator.comparing(Method::getName).thenComparing(Method::toString));
            for (Method method : methods) {
                if (method.isDefault() || !org.reactivestreams.Publisher.class.isAssignableFrom(method.getReturnType())) {
                    continue;
                }
                Object[] arguments = Arrays.stream(method.getParameterTypes()).map(FeatureFlagsContractTest::neutral).toArray();
                try {
                    Object result = method.invoke(bean, arguments);
                    reactor.core.publisher.Flux.from((org.reactivestreams.Publisher<?>) result).blockLast(Duration.ofSeconds(10));
                    outcomes.add("nothing");
                } catch (Throwable thrown) {
                    Throwable root = thrown instanceof java.lang.reflect.InvocationTargetException ite ? ite.getCause() : thrown;
                    if (root instanceof FeatureDisabledException disabled) {
                        return "501 port " + port.getSimpleName() + " (" + disabled.getFeature() + ")";
                    }
                    outcomes.add(root.getClass().getSimpleName());
                }
                break;
            }
        }
        return "off, port " + port.getSimpleName() + " -> " + (outcomes.isEmpty() ? "no bean" : String.join(", ", outcomes));
    }

    private static Object neutral(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == char.class) {
            return '\0';
        }
        return org.springframework.util.ClassUtils.resolvePrimitiveIfNecessary(type) == Long.class ? 0L
                : type == int.class ? 0 : type == double.class ? 0d : type == float.class ? 0f
                : type == short.class ? (short) 0 : (byte) 0;
    }

    /** The root cause, in clear: the missing type of a {@link NoSuchBeanDefinitionException}. */
    private static String cause(Throwable failure) {
        Throwable root = failure;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        if (root instanceof NoSuchBeanDefinitionException missing && missing.getResolvableType() != null) {
            // java.util.List<graal.systems.system.RemoteTargetEndpoint> -> List<RemoteTargetEndpoint>
            return "missing bean " + missing.getResolvableType().toString().replaceAll("\\b[a-z][a-z0-9_]*\\.", "");
        }
        return root.getClass().getSimpleName();
    }

    private static Map<String, Expected> readExpectations() throws IOException {
        Map<String, Expected> lines = new LinkedHashMap<>();
        for (String line : Files.readAllLines(Path.of(EXPECTED), StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] cells = line.split("\t");
            assertThat(cells).as("line '%s': flag, operation (or -), observation[, note]", line).hasSizeGreaterThanOrEqualTo(3);
            lines.put(cells[0], new Expected(cells[0], "-".equals(cells[1]) ? null : cells[1], cells[2]));
        }
        return lines;
    }
}
