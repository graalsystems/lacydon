package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.Garde;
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
 * <strong>Chaque drapeau {@code graal.<service>.<module>.enabled=false}</strong>, un par un, dans
 * le vrai {@code graal-api} : ce qu'il coupe vraiment, et ce que repond l'operation qu'il coupe.
 * Chantier C7 de la revue du 2026-09-27 (« drapeau a false -> 501 », pour chaque drapeau).
 *
 * <h2>La promesse</h2>
 * <p>Regle 2 de {@code CLAUDE.md} et javadoc des {@code *Module} : « mettre la propriete a
 * {@code false} retire la configuration du contexte ; une route dont l'adaptateur est absent
 * repond 501 {@code feature_disabled}, jamais 404 ». Pour un drapeau, cela fait trois choses a
 * verifier : le contexte DEMARRE, la configuration importee par le drapeau est ABSENTE, et
 * l'operation qu'elle servait repond 501.</p>
 *
 * <h2>Ce qui est mesure, drapeau par drapeau</h2>
 * <p>Un contexte complet par drapeau (par {@link GraalApplication#application()}, donc comme
 * {@code main}), sur la base de {@link FullContext} deja migree (Liquibase coupe pour aller vite :
 * environ 3 s par contexte), puis une observation normalisee :</p>
 * <ul>
 *   <li>{@code FAILLE securite : <detail>} : quel que soit le drapeau, un contexte qui demarre doit
 *       refuser une requete anonyme (401), ne rien montrer a une utilisatrice sans affectation, et
 *       rien du locataire B a un jeton du realm A ({@link #security}). Jamais attendu ;</li>
 *   <li>{@code 501 <operation> (<fonction>)} : la promesse est tenue ; la fonction est celle que
 *       nomme la reponse (le drapeau coupe, ou l'{@code operationId} quand c'est le repli du
 *       contrat qui repond) ;</li>
 *   <li>{@code 501 port <Port> (<fonction>)} : le port du module coupe repond
 *       {@code feature_disabled}, pour les drapeaux dont aucune operation n'atteint le port dans ce
 *       harnais sans systeme externe ({@link #callPort}) ;</li>
 *   <li>{@code ne demarre pas} : un autre module exige un bean que seul ce drapeau fournit (le
 *       premier type manquant est journalise) ;</li>
 *   <li>{@code debordement : <configuration>} : la configuration est toujours la, apportee par le
 *       balayage d'un autre module — le drapeau ne coupe rien ;</li>
 *   <li>{@code coupe, anonyme 401} : le contexte demarre sans la configuration, et aucune operation
 *       ne lui est rattachee (drapeau du socle, voir le fichier des attendus) ;</li>
 *   <li>{@code coupe, <operation> -> <statut>} : coupe, et l'operation repond ce statut — un ecart,
 *       SAUF pour une fonction annexe dont la coupure ne doit rien casser (la ligne le dit).</li>
 * </ul>
 *
 * <h2>Les ecarts sont figes</h2>
 * <p>L'observation attendue de chaque drapeau est dans {@value #ATTENDUS}. Toute difference fait
 * echouer le cas : une regression (un drapeau qui ne donne plus son 501) comme une amelioration
 * (un ecart corrige, dont la ligne doit alors etre mise a jour).</p>
 */
@Garde
class FeatureFlagsContractTest {

    static final String ATTENDUS = "src/test/resources/flags/drapeaux.tsv";

    /** Prefixe de la colonne « operation » : appeler le port lui-meme ({@link #callPort}). */
    static final String PORT = "port ";

    private static final List<Class<?>> MODULES = List.of(
            PlatformCoreModule.class, IdentityModule.class, WorkloadsModule.class, CatalogModule.class, EngagementModule.class,
            IntelligenceModule.class);

    private static Map<String, Expected> expectations;

    /** Une ligne de {@value #ATTENDUS} : l'operation a appeler ({@code null} : aucune) et l'observation attendue. */
    record Expected(String flag, String operation, String observation) {
    }

    @BeforeAll
    static void database() throws IOException {
        FullContext.migrate();
        FullContext.seedTwoTenants();
        expectations = readExpectations();
    }

    /** Les drapeaux, lus dans les classes {@code *Module} elles-memes : aucun ne peut etre oublie. */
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
                // Chantier natif (ADR 0107) : un drapeau DÉCIDÉ À L'EXÉCUTION garde sa ligne et son observation.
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
    @DisplayName("chaque drapeau des *Module a une ligne attendue, et chaque ligne un drapeau")
    void everyFlagIsListed() {
        assertThat(new TreeSet<>(expectations.keySet())).isEqualTo(new TreeSet<>(flags().keySet()));
        // 53 au C7 (64 avant que les onze configurations vides sortent des drapeaux) : la lecture
        // des *Module fonctionne, et aucun drapeau n'a disparu sans le dire.
        assertThat(flags()).as("drapeaux des cinq *Module").hasSizeGreaterThanOrEqualTo(53);
    }

    /**
     * Un drapeau dont la configuration ne definit AUCUN bean ne coupe rien : aucune operation ne
     * peut repondre 501, c'est un interrupteur qui ment. Il y en avait onze (les neuf
     * {@code ApiConfiguration}, {@code RbacSecurityConfiguration}, {@code RestApiSecurityConfig}),
     * importees sans drapeau depuis le C7. Lu par le meme analyseur que {@link DisabledModulePorts}.
     */
    @Test
    @DisplayName("chaque drapeau coupe au moins un bean (aucune configuration vide sous drapeau)")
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
        assertThat(empty).as("drapeaux dont la configuration ne definit aucun bean").isEmpty();
    }

    @ParameterizedTest(name = "{0}=false")
    @MethodSource("flagNames")
    @DisplayName("drapeau a false")
    void aDisabledFlag(String flag) {
        Expected expected = expectations.get(flag);
        assertThat(expected).as("ligne de %s pour %s", ATTENDUS, flag).isNotNull();
        String observed = observe(flag, flags().get(flag), expected.operation());
        System.out.printf("FeatureFlagsContractTest : %s=false -> %s%n", flag, observed);
        assertThat(observed).as("%s=false (attendu dans %s)", flag, ATTENDUS).isEqualTo(expected.observation());
    }

    // --- observation ---------------------------------------------------------------------------

    static String observe(String flag, List<Class<?>> configurations, String operation) {
        List<String> args = new ArrayList<>();
        FullContext.properties().forEach((name, value) -> args.add("--" + name + "=" + value));
        args.add("--server.port=0");
        // La base est deja migree (FullContext.migrate) : rejouer Liquibase ne ferait que verifier.
        args.add("--graal.liquibase.enabled=false");
        args.add("--spring.main.banner-mode=off");
        // Arret IMMEDIAT, pas gracieux (2026-10-03). Ce test ferme plus de cinquante contextes, et
        // GracefulShutdown.abort() de Spring Boot 4.1.1 peut boucler pour toujours : il lit
        // shutdownThread non nul, puis attend que shuttingDown passe a vrai — or le fil d'arret,
        // fini entre-temps, l'a remis a faux dans son finally et personne ne le remettra. Mesure :
        // un verify fige 4 h dans context.close() (jstack : GracefulShutdown.sleep/abort, aucun fil
        // d'arret vivant). Ce test ne mesure pas l'arret : immediate suffit et n'a pas la course.
        // Analyse et brouillon de ticket amont : docs/handoff/spring-boot-graceful-shutdown-abort.md.
        // server.shutdown=immediate vient desormais de FullContext.properties() (2026-11-03), pour tous les
        // contextes du harnais. NE PAS le repeter ici : une option repetee sur la ligne de commande devient
        // « immediate,immediate », et la conversion vers Shutdown fait echouer CHAQUE demarrage (mesure :
        // 58 drapeaux « ne demarre pas (IllegalArgumentException) », essai graal-api-essai-2qn2r).
        // Plus de cinquante demarrages : le journal du build garderait des milliers de lignes
        // d'INFO. La cause racine d'un echec est dans l'observation.
        args.add("--logging.level.root=WARN");
        args.add("--logging.level.org.springframework.boot.SpringApplication=OFF");
        args.add("--logging.level.org.springframework.boot.diagnostics=OFF");
        // Les bouchons enregistres (DisabledModulePorts) : journalises, pour la lecture du rapport.
        args.add("--logging.level.graal.systems.app.disabled.DisabledModulePorts=INFO");
        args.add("--" + flag + "=false");

        ConfigurableApplicationContext context;
        try {
            context = GraalApplication.application().run(args.toArray(String[]::new));
        } catch (Throwable failure) {
            // Le type manquant est journalise, pas compare : c'est le PREMIER bean que Spring ne
            // trouve pas, et cet ordre change des qu'on ajoute un bean ailleurs (mesure : il est
            // passe de TenantManagerInputPort a ActionManagerInputPort pour graal.system.domain).
            System.out.printf("FeatureFlagsContractTest : %s=false -> ne demarre pas (%s)%n", flag, cause(failure));
            return "ne demarre pas";
        }
        try (context) {
            int port = ((WebServerApplicationContext) context).getWebServer().getPort();
            String breach = security(port);
            if (breach != null) {
                return "FAILLE securite : " + breach;
            }
            List<String> present = new ArrayList<>();
            // Décidé au démarrage (@RuntimeFlag, ADR 0107) : la porte RETIRE les définitions du drapeau coupé, sa
            // configuration doit donc être absente du contexte, comme quand la condition était évaluée au build.
            for (Class<?> configuration : configurations) {
                if (context.getBeanNamesForType(configuration).length > 0) {
                    present.add(configuration.getSimpleName());
                }
            }
            if (!present.isEmpty()) {
                return "debordement : " + String.join(", ", present);
            }
            if (operation == null) {
                return "coupe, anonyme 401";
            }
            if (operation.startsWith(PORT)) {
                return callPort(context, operation.substring(PORT.length()).trim());
            }
            return call(port, Operation.parse(operation));
        }
    }

    /**
     * Ce qu'aucun drapeau ne doit changer, dans CHAQUE contexte qui demarre. {@code null} si tout
     * tient, sinon le premier ecart :
     * <ul>
     *   <li>une requete anonyme sur une route protegee repond 401 ;</li>
     *   <li>une utilisatrice de A SANS affectation ne lit pas le projet de A (pas de 2xx, pas son nom) ;</li>
     *   <li>un jeton du realm A presente au locataire B ne lit rien de B (pas de 2xx, pas son nom).</li>
     * </ul>
     * Un refus peut venir d'un 501 : un drapeau qui coupe le domaine des locataires coupe aussi leur
     * resolution. Ce n'est pas une faille — rien ne sort. Le temoin positif (l'administrateur de A
     * chez A lit son projet) est dans {@code GraalApplicationContextTest}, avec les drapeaux par
     * defaut : avec un domaine coupe, il n'a pas a passer.
     */
    static String security(int port) {
        int anonymous = exchange(port, "/api/v1/projects", null, null).getKey();
        if (anonymous != 401) {
            return "anonyme GET /projects -> " + anonymous;
        }
        var unassigned = exchange(port, "/api/v1/projects/c7-projet-a",
                FullContext.userToken(FullContext.REALM_A, "sub-c"), FullContext.TENANT_A);
        if (is2xx(unassigned.getKey()) || unassigned.getValue().contains("Projet A")) {
            return "jeton sans affectation -> " + unassigned.getKey();
        }
        var crossed = exchange(port, "/api/v1/projects/c7-projet-b",
                FullContext.userToken(FullContext.REALM_A, "sub-a"), FullContext.TENANT_B);
        if (is2xx(crossed.getKey()) || crossed.getValue().contains("Projet B")) {
            return "jeton du realm A chez le locataire B -> " + crossed.getKey();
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
     * Une operation de la colonne 2 : {@code [A ]METHODE CHEMIN[ | TYPE | CORPS]}.
     * <ul>
     *   <li>{@code A } : sous l'identite d'Alice, administratrice du locataire A, chez A (un jeton
     *       d'UTILISATEUR). Sans lui : le jeton machine {@code platform-admin}, chez {@code graal-admin} ;</li>
     *   <li>{@code CHEMIN} : absolu ({@code /api/v1/...}, {@code /push}, {@code /docs/...}) ;</li>
     *   <li>{@code TYPE} et {@code CORPS} : le type du corps et le corps. Pour
     *       {@code multipart/form-data}, le corps est {@code partie=contenu JSON}.</li>
     * </ul>
     * Le libelle (dans l'observation) est la partie avant le premier {@code |}.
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
        return "coupe, " + operation.label() + " -> " + (response == null ? "?" : response.getKey());
    }

    /** La fonction nommee par la reponse 501 : « La fonction « X » n'est pas activee… ». */
    static String feature(String body) {
        Matcher matcher = FEATURE.matcher(body);
        return matcher.find() ? matcher.group(1) : "?";
    }

    private static final Pattern FEATURE = Pattern.compile("«\\s*([^»]+?)\\s*»");

    /**
     * Le port lui-meme, pour un drapeau dont AUCUNE operation n'atteint le port dans ce harnais sans
     * un systeme externe (l'API d'administration de Keycloak, le service low-code) : chaque bean du
     * port est appele sur une methode reactive, et doit rendre {@link FeatureDisabledException}. Le
     * passage de cette exception a 501 est prouve par les autres lignes.
     */
    private static String callPort(ConfigurableApplicationContext context, String type) {
        Class<?> port;
        try {
            port = Class.forName(type);
        } catch (ClassNotFoundException e) {
            return "port introuvable : " + type;
        }
        Map<String, ?> beans = context.getBeansOfType(port);
        List<String> outcomes = new ArrayList<>();
        for (Object bean : beans.values()) {
            // Par NOM : l'ordre de getMethods() n'est pas spécifié, et un port dont une méthode rend
            // Mono.empty() exprès (une suppression sans rien à supprimer) donnait un verdict au hasard.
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
                    outcomes.add("rien");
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
        return "coupe, port " + port.getSimpleName() + " -> " + (outcomes.isEmpty() ? "aucun bean" : String.join(", ", outcomes));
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

    /** La cause racine, en clair : le type manquant d'un {@link NoSuchBeanDefinitionException}. */
    private static String cause(Throwable failure) {
        Throwable root = failure;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        if (root instanceof NoSuchBeanDefinitionException missing && missing.getResolvableType() != null) {
            // java.util.List<graal.systems.system.RemoteTargetEndpoint> -> List<RemoteTargetEndpoint>
            return "bean manquant " + missing.getResolvableType().toString().replaceAll("\\b[a-z][a-z0-9_]*\\.", "");
        }
        return root.getClass().getSimpleName();
    }

    private static Map<String, Expected> readExpectations() throws IOException {
        Map<String, Expected> lines = new LinkedHashMap<>();
        for (String line : Files.readAllLines(Path.of(ATTENDUS), StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] cells = line.split("\t");
            assertThat(cells).as("ligne « %s » : drapeau, operation (ou -), observation[, note]", line).hasSizeGreaterThanOrEqualTo(3);
            lines.put(cells[0], new Expected(cells[0], "-".equals(cells[1]) ? null : cells[1], cells[2]));
        }
        return lines;
    }
}
