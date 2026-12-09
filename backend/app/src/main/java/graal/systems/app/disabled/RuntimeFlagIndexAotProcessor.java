package graal.systems.app.disabled;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.aop.SpringProxy;
import org.springframework.aop.framework.Advised;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.beans.factory.aot.BeanFactoryInitializationAotContribution;
import org.springframework.beans.factory.aot.BeanFactoryInitializationAotProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.core.DecoratingProxy;
import org.springframework.core.env.Environment;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.util.ClassUtils;

import java.lang.reflect.Method;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Au build AOT (chantier natif, ADR 0107) : calcule l'index de {@link RuntimeFlagGate} — qui fournit quoi, sous quelle
 * garde — tant que les définitions portent encore leurs métadonnées et que les classes se relisent, et l'écrit dans
 * {@value RuntimeFlagIndex#RESOURCE}. Au démarrage d'une application traitée par l'AOT (JVM ou image native), la porte
 * le lit au lieu de refaire l'analyse.
 *
 * <p>Déclare aussi pour l'image native ce que la porte crée à l'exécution : la ressource de l'index, et un mandataire
 * JDK par port qu'un drapeau coupé peut laisser sans adaptateur (les bouchons 501 de {@link DisabledModulePorts}), et le
 * mandataire de Spring AOP qui l'enveloppe ({@link #registerStubHints}).</p>
 */
public class RuntimeFlagIndexAotProcessor implements BeanFactoryInitializationAotProcessor {

    @Override
    public BeanFactoryInitializationAotContribution processAheadOfTime(ConfigurableListableBeanFactory beanFactory) {
        // Seulement le contexte de l'application : le contexte enfant de gestion (port d'administration) passe aussi par
        // l'AOT, sans porte ni drapeaux — et il réécrirait la même ressource (mesuré : « already exists »).
        if (beanFactory.getBeanNamesForType(RuntimeFlagGate.class, false, false).length == 0) {
            return null;
        }
        Environment environment = beanFactory.getBean(Environment.class);
        ClassLoader classLoader = beanFactory.getBeanClassLoader() != null ? beanFactory.getBeanClassLoader()
                : ClassUtils.getDefaultClassLoader();
        DisabledModulePorts probe = new DisabledModulePorts();
        probe.setEnvironment(environment);
        probe.setResourceLoader(new DefaultResourceLoader(classLoader));
        probe.setBeanClassLoader(classLoader);
        RuntimeFlagIndex index = RuntimeFlagIndex.annotations(beanFactory).merge(RuntimeFlagIndex.flags(probe));
        String text = index.write();
        Set<Class<?>> ports = new LinkedHashSet<>();
        for (RuntimeFlagIndex.Entry entry : index.entries().values()) {
            if (!entry.flags().isEmpty() && !entry.type().isEmpty()) {
                ports.addAll(DisabledModulePorts.portsOf(ClassUtils.resolveClassName(entry.type(), classLoader)));
            }
        }
        return (generationContext, code) -> {
            generationContext.getGeneratedFiles().addResourceFile(RuntimeFlagIndex.RESOURCE, text);
            RuntimeHints hints = generationContext.getRuntimeHints();
            hints.resources().registerPattern(RuntimeFlagIndex.RESOURCE);
            for (Class<?> port : ports) {
                registerStubHints(hints, port);
            }
        };
    }

    /**
     * Les deux mandataires d'un bouchon 501 : le sien ({@link DisabledModulePorts#stub}), et celui de Spring AOP qui
     * l'enveloppe quand un conseiller s'applique au port — un {@code @Transactional} sur une méthode du port suffit
     * (cible = mandataire JDK, donc mandataire JDK [port, SpringProxy, Advised, DecoratingProxy]). L'AOT ne déclare
     * ce second mandataire que pour les définitions qu'il voit ; le bouchon naît au démarrage, il ne le voit pas.
     * Mesuré le 2026-11-07 (flags-native.sh) : {@code graal.iam.domain.enabled=false} et
     * {@code graal.iam.jdbc-iam-storage.enabled=false}, le binaire refusait de démarrer sur
     * {@code RoleManagerInputPort} (MissingReflectionRegistrationError).
     */
    static void registerStubHints(RuntimeHints hints, Class<?> port) {
        hints.proxies().registerJdkProxy(port);
        hints.proxies().registerJdkProxy(port, SpringProxy.class, Advised.class, DecoratingProxy.class);
        hints.reflection().registerType(port, MemberCategory.INVOKE_PUBLIC_METHODS);
        // Les méthodes `default` du bouchon passent par un MethodHandle sur leur interface de DÉCLARATION
        // (DisabledModulePorts#stub), qui peut être une interface mère du port.
        for (Method method : port.getMethods()) {
            if (method.isDefault() && method.getDeclaringClass() != port) {
                hints.reflection().registerType(method.getDeclaringClass(), MemberCategory.INVOKE_PUBLIC_METHODS);
            }
        }
    }
}
