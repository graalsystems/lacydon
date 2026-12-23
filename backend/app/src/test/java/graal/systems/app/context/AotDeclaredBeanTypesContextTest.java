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
 * <strong>The DECLARED type of a {@code @Bean} is the one AOT bakes in</strong> (native workstream, ADR 0107
 * "Native"). On the JVM, Spring looks at the INSTANCE: a {@code @Bean} that declares an interface and returns
 * a class carrying {@code @Value} or a destroy method works. In AOT mode, and therefore
 * in the native binary, the generated code only knows the return type of the method:
 * <ul>
 *   <li>a named destroy method absent from the declared type makes startup refuse ("Could not
 *       find a destroy method named 'dispose'", {@code R2dbcConfiguration#connectionFactory}, 2026-11-06);</li>
 *   <li>a {@code @Value}/{@code @Autowired}/{@code @Inject}/{@code @Resource} field or method of the
 *       concrete class is NEVER injected, silently: {@code keycloak.auth-endpoint} stayed null in
 *       {@code TenantBasedReactiveAuthenticationManagerResolver} and every authenticated request returned 500
 *       ("URI is not absolute", measured by {@code dev/smoke/smoke.sh} against the binary, 2026-11-07);</li>
 *   <li>a {@code @PostConstruct}/{@code @PreDestroy} of the concrete class is not called.</li>
 * </ul>
 * This test walks the ALREADY created singletons of the real context and compares, for each factory
 * method definition, the instance with the declared type. The remedy: declare the exact type (covariant return).
 */
class AotDeclaredBeanTypesContextTest extends FullContextTest {

    private static final List<Class<? extends Annotation>> LIFECYCLE = List.of(
            Value.class, Autowired.class, Resource.class, PostConstruct.class, PreDestroy.class);

    @Test
    @DisplayName("no @Bean hides from AOT an injection, a lifecycle method or a destroy method of its instance")
    void everyFactoryMethodDeclaresWhatTheInstanceNeeds() {
        assertThat(new TreeSet<>(problemsIn(this.context))).as("declare the EXACT type in the signature of the @Bean").isEmpty();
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
                        problems.add(name + ": destroy method '" + destroyName + "' missing from the declared type "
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
                            problems.add(name + ": @" + annotation.getSimpleName() + " on " + c.getSimpleName() + "."
                                    + (member instanceof java.lang.reflect.Member m ? m.getName() : member)
                                    + ", invisible to AOT: the @Bean declares " + declared.getName());
                        }
                    }
                }
            }
        }
        return problems;
    }
}
