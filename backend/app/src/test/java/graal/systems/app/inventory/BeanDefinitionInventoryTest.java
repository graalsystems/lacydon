package graal.systems.app.inventory;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.GraalApplication;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringApplicationHook;
import org.springframework.boot.SpringApplicationRunListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.util.ClassUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * L'inventaire des definitions de beans de {@code graal-api}, compare a une reference commitee
 * ({@code src/test/resources/inventory/bean-definitions.txt}).
 *
 * <h2>Pourquoi</h2>
 * <p>Le renommage des paquets (C5) et la fusion des modules (C8) deplacent des centaines de
 * classes que Spring trouve par {@code @Import}, {@code @ComponentScan} et auto-configuration. Un
 * balayage qui ne couvre plus un paquet renomme, un {@code @ConditionalOnClass} sur un FQCN ecrit
 * en chaine, une configuration perdue dans un {@code @Import} : tout compile, et un bean manque —
 * ce qui ne se voit qu'a l'appel de la route, en 501 ou en 500. Ce test rend la perte visible.</p>
 *
 * <h2>Comment, sans base ni Keycloak</h2>
 * <p>L'application demarre par SON {@code main} ({@link GraalApplication#main}, donc son
 * generateur de noms de beans, son {@code application.yml}, {@code graal-defaults.yml} et les
 * drapeaux par defaut), et s'arrete juste avant les singletons : un {@link SpringApplicationHook}
 * appelle {@link GenericApplicationContext#refreshForAotProcessing}, qui execute les
 * post-processeurs de fabrique (balayages, {@code @Import}, {@code @Bean}, conditions) sans
 * instancier un seul bean applicatif — la phase qu'utilise l'AOT de Spring au build — puis
 * abandonne le demarrage ({@link SpringApplication.AbandonedRunException}).</p>
 *
 * <h2>Ce qui est compare</h2>
 * <p>Une ligne par definition : le nom SANS PAQUET de son type ({@link ClassUtils#getShortName},
 * {@code WorkloadsModule.CodeApi}), suivi, pour une methode {@code @Bean}, de sa classe et de son
 * nom. Pas les noms de beans : {@code FullyQualifiedAnnotationBeanNameGenerator} y met le paquet,
 * que C5 change. La liste est triee ; la comparaison est un multi-ensemble.</p>
 *
 * <h2>Mettre a jour la reference</h2>
 * <p>Un ajout ou un retrait VOULU de bean :
 * {@code INVENTORY_UPDATE=true ./mvnw -pl app -am test -Dtest=BeanDefinitionInventoryTest
 * -Dsurefire.failIfNoSpecifiedTests=false}, puis relire le diff. Un renommage ou une fusion ne
 * regenere RIEN.</p>
 */
class BeanDefinitionInventoryTest {

    private static final Path REFERENCE = Path.of("src/test/resources/inventory/bean-definitions.txt");
    private static final boolean UPDATE = Boolean.getBoolean("inventory.update")
            || Boolean.parseBoolean(System.getenv("INVENTORY_UPDATE"));

    /**
     * Les auto-configurations des bibliotheques de TEST du module (C7 : Testcontainers pour
     * {@code GraalApplicationContextTest}, Spring Modulith pour {@code ModularityTest}). Elles sont
     * sur le classpath de ce test, pas dans {@code graal-api.jar} : les laisser entrer ferait
     * mentir l'inventaire, qui decrit l'application livree.
     */
    private static final String TEST_ONLY_AUTO_CONFIGURATIONS = "--spring.autoconfigure.exclude="
            + "org.springframework.boot.testcontainers.properties.TestcontainersPropertySourceAutoConfiguration,"
            + "org.springframework.boot.testcontainers.service.connection.ServiceConnectionAutoConfiguration,"
            + "org.springframework.modulith.core.config.ApplicationModuleInitializerRuntimeVerification";

    private static final String HEADER = """
            # Inventaire des definitions de beans de graal-api (drapeaux par defaut), enregistrement
            # seul : voir BeanDefinitionInventoryTest. Une ligne par definition, triee :
            #   <type sans paquet>[ <- <classe de configuration sans paquet>#<methode @Bean>]
            # Genere par INVENTORY_UPDATE=true ; ne jamais editer a la main.
            """;

    @Test
    @DisplayName("les definitions de beans sont celles de la reference, au nom de classe pres")
    void theRegisteredBeansMatchTheReference() throws IOException {
        List<String> inventory = inventory();
        assertThat(inventory).as("definitions enregistrees").isNotEmpty();

        if (UPDATE) {
            Files.createDirectories(REFERENCE.getParent());
            Files.writeString(REFERENCE, HEADER + String.join("\n", inventory) + "\n", StandardCharsets.UTF_8);
            return;
        }

        assertThat(REFERENCE).as("reference (INVENTORY_UPDATE=true pour la creer)").exists();
        List<String> expected = Files.readAllLines(REFERENCE, StandardCharsets.UTF_8).stream()
                .filter(line -> !line.isBlank() && !line.startsWith("#"))
                .toList();

        Map<String, Long> missing = difference(expected, inventory);
        Map<String, Long> added = difference(inventory, expected);
        if (!missing.isEmpty() || !added.isEmpty()) {
            fail(String.format("L'inventaire des beans a change (%d definitions attendues, %d enregistrees).%n"
                            + "DISPARUES (%d) :%n%s%nAPPARUES (%d) :%n%s%n"
                            + "Changement voulu ? Regenerer (INVENTORY_UPDATE=true) et relire le diff. Sinon, un bean s'est perdu.",
                    expected.size(), inventory.size(),
                    missing.values().stream().mapToLong(Long::longValue).sum(), describe(missing),
                    added.values().stream().mapToLong(Long::longValue).sum(), describe(added)));
        }
    }

    /** Demarre graal-api jusqu'aux definitions, sans singletons, et en rend l'inventaire trie. */
    static List<String> inventory() {
        AtomicReference<ConfigurableListableBeanFactory> captured = new AtomicReference<>();
        SpringApplicationHook hook = application -> new SpringApplicationRunListener() {
            @Override
            public void contextLoaded(ConfigurableApplicationContext context) {
                ((GenericApplicationContext) context).refreshForAotProcessing(new RuntimeHints());
                captured.set(context.getBeanFactory());
                throw new SpringApplication.AbandonedRunException(context);
            }
        };

        ConfigurableApplicationContext context = null;
        try {
            SpringApplication.withHook(hook, () -> GraalApplication.main(new String[]{TEST_ONLY_AUTO_CONFIGURATIONS}));
            fail("le demarrage aurait du etre abandonne apres l'enregistrement des definitions");
        } catch (SpringApplication.AbandonedRunException abandoned) {
            context = abandoned.getApplicationContext();
        }

        try {
            ConfigurableListableBeanFactory factory = captured.get();
            assertThat(factory).as("fabrique capturee").isNotNull();
            List<String> lines = new ArrayList<>();
            for (String name : factory.getBeanDefinitionNames()) {
                lines.add(line(factory, name));
            }
            lines.sort(null);
            return lines;
        } finally {
            if (context != null) {
                context.close();
            }
        }
    }

    private static String line(ConfigurableListableBeanFactory factory, String name) {
        BeanDefinition definition = factory.getBeanDefinition(name);
        String line = shortName(factory.getType(name, false));
        String factoryMethod = definition.getFactoryMethodName();
        if (factoryMethod != null) {
            String factoryBean = definition.getFactoryBeanName();
            String declaring = factoryBean != null
                    ? shortName(factory.getType(factoryBean, false))
                    : shortName(definition.getBeanClassName());
            line += " <- " + declaring + "#" + factoryMethod;
        }
        return line;
    }

    private static String shortName(Class<?> type) {
        return type == null ? "?" : ClassUtils.getShortName(ClassUtils.getUserClass(type));
    }

    private static String shortName(String className) {
        return className == null ? "?" : ClassUtils.getShortName(className);
    }

    private static Map<String, Long> difference(List<String> from, List<String> minus) {
        Map<String, Long> counts = from.stream()
                .collect(Collectors.groupingBy(Function.identity(), TreeMap::new, Collectors.counting()));
        minus.forEach(line -> counts.computeIfPresent(line, (k, n) -> n > 1 ? n - 1 : null));
        return counts;
    }

    private static String describe(Map<String, Long> lines) {
        if (lines.isEmpty()) {
            return "  (aucune)";
        }
        return lines.entrySet().stream()
                .map(e -> "  " + e.getKey() + (e.getValue() > 1 ? "  x" + e.getValue() : ""))
                .collect(Collectors.joining("\n"));
    }
}
