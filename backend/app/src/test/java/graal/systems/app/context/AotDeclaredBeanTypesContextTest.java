package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.util.ReflectionUtils;

import java.lang.annotation.Annotation;
import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * <strong>Le type DÉCLARÉ d'un {@code @Bean} est celui que grave l'AOT</strong> (chantier natif, ADR 0107
 * « Natif »). Sur la JVM, Spring regarde l'INSTANCE : un {@code @Bean} qui déclare une interface et rend
 * une classe portant des {@code @Value} ou une méthode de destruction fonctionne. En mode AOT, et donc
 * dans le binaire natif, le code généré ne connaît que le type de retour de la méthode :
 * <ul>
 *   <li>une méthode de destruction nommée absente du type déclaré fait refuser le démarrage (« Could not
 *       find a destroy method named 'dispose' », {@code R2dbcConfiguration#connectionFactory}, 2026-11-06) ;</li>
 *   <li>un champ ou une méthode {@code @Value}/{@code @Autowired}/{@code @Inject}/{@code @Resource} de la
 *       classe concrète n'est JAMAIS injecté, en silence : {@code keycloak.auth-endpoint} restait nul dans
 *       {@code TenantBasedReactiveAuthenticationManagerResolver} et chaque requête authentifiée rendait 500
 *       (« URI is not absolute », mesuré par {@code dev/smoke/smoke.sh} contre le binaire, 2026-11-07) ;</li>
 *   <li>un {@code @PostConstruct}/{@code @PreDestroy} de la classe concrète n'est pas appelé.</li>
 * </ul>
 * Ce test parcourt les singletons DÉJÀ créés du vrai contexte et compare, pour chaque définition par
 * méthode de fabrique, l'instance au type déclaré. Le remède : déclarer le type exact (retour covariant).
 */
class AotDeclaredBeanTypesContextTest extends FullContextTest {

    private static final List<Class<? extends Annotation>> LIFECYCLE = List.of(
            Value.class, Autowired.class, Resource.class, PostConstruct.class, PreDestroy.class);

    @Test
    @DisplayName("aucun @Bean ne cache à l'AOT une injection, un cycle de vie ou une méthode de destruction de son instance")
    void everyFactoryMethodDeclaresWhatTheInstanceNeeds() {
        assertThat(new TreeSet<>(problemsIn(this.context))).as("déclarer le type EXACT dans la signature du @Bean").isEmpty();
    }

    static List<String> problemsIn(ConfigurableApplicationContext context) {
        ConfigurableListableBeanFactory factory = context.getBeanFactory();
        List<String> problems = new ArrayList<>();
        for (String name : factory.getBeanDefinitionNames()) {
            if (!(factory.getMergedBeanDefinition(name) instanceof RootBeanDefinition definition)) {
                continue;
            }
            Method method = definition.getResolvedFactoryMethod();
            Object instance = factory.containsSingleton(name) ? factory.getSingleton(name) : null;
            if (method == null || instance == null) {
                continue;
            }
            Class<?> declared = method.getReturnType();
            Class<?> actual = AopUtils.getTargetClass(instance);
            if (declared == actual || !declared.isAssignableFrom(actual)) {
                continue;
            }
            String[] destroy = definition.getDestroyMethodNames();
            if (destroy != null) {
                for (String destroyName : destroy) {
                    if (!AbstractBeanDefinition.INFER_METHOD.equals(destroyName)
                            && ReflectionUtils.findMethod(declared, destroyName) == null) {
                        problems.add(name + " : méthode de destruction « " + destroyName + " » absente du type déclaré "
                                + declared.getName() + " (instance " + actual.getName() + ")");
                    }
                }
            }
            for (Class<?> c = actual; c != null && c != Object.class && !(c.isAssignableFrom(declared) && !declared.isInterface()); c = c.getSuperclass()) {
                List<AccessibleObject> members = new ArrayList<>(List.of(c.getDeclaredFields()));
                members.addAll(List.of(c.getDeclaredMethods()));
                for (AccessibleObject member : members) {
                    for (Class<? extends Annotation> annotation : LIFECYCLE) {
                        if (member.isAnnotationPresent(annotation)) {
                            problems.add(name + " : @" + annotation.getSimpleName() + " sur " + c.getSimpleName() + "."
                                    + (member instanceof java.lang.reflect.Member m ? m.getName() : member)
                                    + ", invisible pour l'AOT : le @Bean déclare " + declared.getName());
                        }
                    }
                }
            }
        }
        return problems;
    }
}
