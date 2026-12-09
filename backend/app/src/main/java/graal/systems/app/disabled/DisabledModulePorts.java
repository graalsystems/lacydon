package graal.systems.app.disabled;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.modules.CatalogModule;
import graal.systems.app.modules.EngagementModule;
import graal.systems.app.modules.IdentityModule;
import graal.systems.app.modules.IntelligenceModule;
import graal.systems.app.modules.PlatformCoreModule;
import graal.systems.app.modules.WorkloadsModule;
import graal.systems.core.FeatureDisabledException;
import lombok.extern.slf4j.Slf4j;
import org.reactivestreams.Publisher;
import org.springframework.beans.factory.BeanClassLoaderAware;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.EnvironmentAware;
import org.springframework.context.ResourceLoaderAware;
import org.springframework.context.annotation.AnnotatedBeanDefinitionReader;
import org.springframework.context.annotation.ConfigurationClassPostProcessor;
import org.springframework.context.annotation.FullyQualifiedAnnotationBeanNameGenerator;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;
import org.springframework.util.ClassUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Les ports d'un module <strong>coupe par son drapeau</strong>, que plus aucun module ne fournit :
 * un bouchon qui repond 501 {@code feature_disabled}, pour que {@code graal-api} demarre quand meme
 * et que l'operation coupee le dise.
 *
 * <h2>Le probleme (C7, verification du 2026-09-28)</h2>
 * <p>Regle 2 de {@code CLAUDE.md} : {@code graal.<service>.<module>.enabled=false} coupe le module,
 * et ses operations repondent 501. Mesure par {@code FeatureFlagsContractTest} : 26 drapeaux sur 64
 * empechaient le DEMARRAGE, parce qu'un autre module injecte un port que seul le module coupe
 * fournissait — le domaine de billing coupe, et {@code BillingBridges} ne trouve plus le
 * {@code TenantManagerInputPort} de billing ; le stockage JDBC coupe, et le domaine ne trouve plus
 * son depot. {@link DisabledModuleAdapters} ecrit ces bouchons a la main, port par port, pour les
 * cinq stockages S3 : a raison d'une centaine de ports par domaine, la main ne suit pas.</p>
 *
 * <h2>Le mecanisme</h2>
 * <ol>
 *   <li>Les drapeaux sont lus dans les classes {@code *Module} elles-memes (la meme lecture que
 *       {@code FeatureFlagsContractTest}) et evalues contre l'{@link Environment} avec la regle de
 *       {@link ConditionalOnProperty} ({@code havingValue = "true"}, {@code matchIfMissing}) : un
 *       drapeau en cascade est coupe des qu'UN de ses noms l'est.</li>
 *   <li>Pour chaque module coupe, ses configurations sont analysees dans une fabrique de beans
 *       JETABLE, par le {@link ConfigurationClassPostProcessor} de Spring lui-meme : balayages et
 *       leurs filtres d'exclusion, {@code @Import}, methodes {@code @Bean}, conditions. Rien n'y est
 *       instancie ; on n'en lit que les TYPES des definitions.</li>
 *   <li>Les interfaces {@code graal.systems.*} de ces types sont les ports du module. Un bouchon
 *       n'est enregistre que pour un port que PLUS AUCUNE definition du vrai contexte ne fournit :
 *       un autre module qui l'implemente garde la main, et un bouchon ecrit a la main
 *       ({@link DisabledModuleAdapters}, {@link DisabledAdapters}) aussi.</li>
 * </ol>
 *
 * <p>Il tourne APRES l'analyse des configurations du vrai contexte (c'est un
 * {@link BeanDefinitionRegistryPostProcessor} ordinaire, que Spring appelle apres le
 * {@code ConfigurationClassPostProcessor}, prioritaire) : c'est ce qui lui permet de voir toutes les
 * definitions, la ou un {@code @ConditionalOnMissingBean} pose sur une classe de {@code app} serait
 * evalue trop tot (voir {@link DisabledModuleAdapters}).</p>
 *
 * <h2>Ce que repond un bouchon</h2>
 * <ul>
 *   <li>{@code Mono}, {@code Flux}, tout {@code Publisher} : l'erreur {@link FeatureDisabledException},
 *       traduite en 501 par {@link FeatureDisabledWebExceptionHandler} ;</li>
 *   <li>{@code isSupported…}/{@code supports…} : {@code true} — c'est le bouchon qui repond pour le
 *       locataire, sinon le domaine repondrait « configuration du locataire en erreur », ce qui est
 *       faux (meme choix que {@link DisabledModuleAdapters}) ;</li>
 *   <li>une methode {@code default} de l'interface : elle-meme (elle finit par appeler une methode
 *       abstraite, donc le bouchon) ;</li>
 *   <li>tout le reste : leve {@link FeatureDisabledException}.</li>
 * </ul>
 *
 * <p>Avec les drapeaux par defaut, aucun module n'est coupe et cette classe n'enregistre AUCUN
 * bouchon : l'inventaire des definitions ({@code BeanDefinitionInventoryTest}) ne gagne qu'elle-meme.</p>
 */
@Slf4j
@Component
public class DisabledModulePorts implements BeanDefinitionRegistryPostProcessor, EnvironmentAware,
        ResourceLoaderAware, BeanClassLoaderAware {

    /** Les cinq classes qui portent les drapeaux, dans l'ordre de {@code GraalApplication}. */
    public static final List<Class<?>> MODULES = List.of(
            PlatformCoreModule.class, IdentityModule.class, WorkloadsModule.class, CatalogModule.class, EngagementModule.class,
            IntelligenceModule.class);

    /** Prefixe des noms de beans des bouchons (un nom de bean ne peut pas etre un FQCN d'interface deja pris). */
    public static final String BEAN_NAME_PREFIX = "disabledModulePort:";

    private Environment environment;
    private ResourceLoader resourceLoader;
    private ClassLoader classLoader = ClassUtils.getDefaultClassLoader();
    private ConfigurableListableBeanFactory excludeFiltersSource;

    /** La fabrique dont l'analyse reprend les filtres d'exclusion des balayages ({@link TypeExcludeFilter}). */
    public void setExcludeFiltersSource(ConfigurableListableBeanFactory source) {
        this.excludeFiltersSource = source;
    }

    /** Un drapeau lu dans un {@code *Module} : sa propriete (ou ses proprietes, en cascade) et ses configurations. */
    public record Flag(List<String> properties, List<Class<?>> configurations) {

        /** {@code graal.billing.domain.enabled} → {@code billing.domain} : le nom de la fonction dans la reponse 501. */
        public static String feature(String property) {
            return property.replaceFirst("^graal\\.", "").replaceFirst("\\.enabled$", "");
        }
    }

    /** Les drapeaux des cinq {@code *Module}, un par classe interne conditionnee qui importe une configuration. */
    public static List<Flag> flags() {
        List<Flag> flags = new ArrayList<>();
        for (Class<?> module : MODULES) {
            for (Class<?> inner : module.getDeclaredClasses()) {
                ConditionalOnProperty condition = inner.getAnnotation(ConditionalOnProperty.class);
                Import imports = inner.getAnnotation(Import.class);
                if (condition == null || imports == null) {
                    continue;
                }
                String[] names = condition.name().length > 0 ? condition.name() : condition.value();
                String prefix = condition.prefix().isEmpty() ? "" : condition.prefix() + ".";
                flags.add(new Flag(Arrays.stream(names).map(name -> prefix + name).toList(), List.of(imports.value())));
            }
        }
        return flags;
    }

    /**
     * La propriete qui coupe ce drapeau dans cet environnement, ou {@code null} s'il est actif. Meme
     * regle que {@code OnPropertyCondition} pour {@code havingValue = "true", matchIfMissing = true}.
     */
    static String disablingProperty(Flag flag, Environment environment) {
        for (String property : flag.properties()) {
            String value = environment.getProperty(property);
            if (value != null && !"true".equalsIgnoreCase(value)) {
                return property;
            }
        }
        return null;
    }

    @Override
    public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) {
        if (!(registry instanceof ConfigurableListableBeanFactory factory)) {
            return;
        }
        Map<Class<?>, String> ports = new LinkedHashMap<>();
        for (Flag flag : flags()) {
            String property = disablingProperty(flag, this.environment);
            if (property == null) {
                continue;
            }
            String feature = Flag.feature(property);
            Set<Class<?>> provided;
            try {
                setExcludeFiltersSource(factory);
                provided = providedTypes(flag.configurations());
            } catch (RuntimeException | LinkageError unreadable) {
                // Sans bouchon, le demarrage echouera sur le premier port manquant, avec sa cause :
                // c'est le comportement d'avant cette classe, pas un nouveau mode de panne.
                log.warn("Fonction coupee « {} » : configurations illisibles, aucun bouchon ({})", feature, unreadable.toString());
                continue;
            }
            for (Class<?> port : ports(provided)) {
                ports.putIfAbsent(port, feature);
            }
        }
        for (Map.Entry<Class<?>, String> entry : ports.entrySet()) {
            Class<?> port = entry.getKey();
            if (factory.getBeanNamesForType(port, true, false).length > 0) {
                continue;
            }
            registry.registerBeanDefinition(BEAN_NAME_PREFIX + port.getName(), definition(port, entry.getValue()));
            log.info("Fonction coupee « {} » : {} repond 501 feature_disabled", entry.getValue(), port.getName());
        }
    }

    /**
     * Les types que ces configurations definiraient si elles etaient actives, lus par le
     * {@link ConfigurationClassPostProcessor} de Spring dans une fabrique jetable. Aucune instance.
     */
    public Set<Class<?>> providedTypes(List<Class<?>> configurations) {
        return new LinkedHashSet<>(provided(configurations).values());
    }

    /**
     * Les definitions (nom → type) que ces configurations enregistreraient, hors infrastructure de
     * Spring ({@link BeanDefinition#ROLE_INFRASTRUCTURE} : les post-processeurs que la fabrique
     * jetable enregistre d'office). Aucune instance.
     */
    public Map<String, Class<?>> provided(List<Class<?>> configurations) {
        DefaultListableBeanFactory probe = new DefaultListableBeanFactory();
        probe.setBeanClassLoader(this.classLoader);
        // Les filtres d'exclusion des balayages (TypeExcludeFilter) sont des BEANS du vrai contexte : sans eux, la
        // fabrique jetable verrait ce que le vrai contexte écarte (les TestApplication des anciens modules, sur le
        // classpath de test — mesuré le 2026-11-05 : R2dbcConfiguration attribuée à huit drapeaux au lieu d'un).
        if (this.excludeFiltersSource != null) {
            for (String name : this.excludeFiltersSource.getBeanNamesForType(TypeExcludeFilter.class, false, false)) {
                Object filter = this.excludeFiltersSource.getSingleton(name);
                if (filter != null && !probe.containsSingleton(name)) {
                    probe.registerSingleton(name, filter);
                }
            }
        }
        AnnotatedBeanDefinitionReader reader = new AnnotatedBeanDefinitionReader(probe, this.environment);
        reader.setBeanNameGenerator(FullyQualifiedAnnotationBeanNameGenerator.INSTANCE);
        configurations.forEach(reader::register);
        ConfigurationClassPostProcessor parser = new ConfigurationClassPostProcessor();
        parser.setEnvironment(this.environment);
        parser.setResourceLoader(this.resourceLoader);
        parser.setBeanClassLoader(this.classLoader);
        parser.setBeanNameGenerator(FullyQualifiedAnnotationBeanNameGenerator.INSTANCE);
        parser.postProcessBeanDefinitionRegistry(probe);
        Map<String, Class<?>> definitions = new LinkedHashMap<>();
        for (String name : probe.getBeanDefinitionNames()) {
            if (probe.getBeanDefinition(name).getRole() == BeanDefinition.ROLE_INFRASTRUCTURE) {
                continue;
            }
            try {
                Class<?> type = probe.getType(name, false);
                if (type != null) {
                    definitions.put(name, type);
                }
            } catch (RuntimeException | LinkageError unresolvable) {
                log.debug("Type de {} non resolu dans la fabrique jetable : {}", name, unresolvable.toString());
            }
        }
        return definitions;
    }

    /**
     * Les ports parmi ces types : leurs interfaces {@code graal.systems.*} (hors {@code app}) qui
     * declarent au moins une methode abstraite — une interface de constantes n'est pas un port.
     */
    static Set<Class<?>> ports(Set<Class<?>> types) {
        Set<Class<?>> ports = new LinkedHashSet<>();
        for (Class<?> type : types) {
            Set<Class<?>> candidates = new LinkedHashSet<>(ClassUtils.getAllInterfacesForClassAsSet(type));
            if (type.isInterface()) {
                candidates.add(type);
            }
            for (Class<?> candidate : candidates) {
                if (candidate.getName().startsWith("graal.systems.")
                        && !candidate.getName().startsWith("graal.systems.app.")
                        && Arrays.stream(candidate.getMethods()).anyMatch(DisabledModulePorts::isAbstract)) {
                    ports.add(candidate);
                }
            }
        }
        return ports;
    }

    /** Les ports que fournit ce type (voir {@link #ports(Set)}). */
    public static Set<Class<?>> portsOf(Class<?> type) {
        return ports(Set.of(type));
    }

    private static boolean isAbstract(Method method) {
        return Modifier.isAbstract(method.getModifiers());
    }

    @SuppressWarnings("unchecked")
    static RootBeanDefinition definition(Class<?> port, String feature) {
        RootBeanDefinition definition = new RootBeanDefinition((Class<Object>) port, () -> stub(port, feature));
        definition.setTargetType(port);
        definition.setAttribute(FeatureDisabledException.CODE, feature);
        return definition;
    }

    /** Le bouchon d'un port : 501 {@code feature_disabled} pour {@code feature}. */
    public static Object stub(Class<?> port, String feature) {
        InvocationHandler handler = (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) {
                return switch (method.getName()) {
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "501 feature_disabled " + feature + " (" + port.getName() + ")";
                    default -> throw new UnsupportedOperationException(method.toString());
                };
            }
            if (method.isDefault()) {
                // Pas InvocationHandler.invokeDefault : en image native il appelle par réflexion la méthode privée
                // `proxyClassLookup` de la classe de mandataire GÉNÉRÉE, qu'aucune déclaration ne peut nommer
                // (mesuré le 2026-11-07, flags-native.sh, `graal.iam.domain.enabled=false` : RbacService, réponse
                // jamais rendue). Un MethodHandle sur le PORT ne demande que la réflexion du port, déclarée au build
                // (RuntimeFlagIndexAotProcessor#registerStubHints).
                Class<?> declaring = method.getDeclaringClass();
                return MethodHandles.privateLookupIn(declaring, MethodHandles.lookup())
                        .unreflectSpecial(method, declaring)
                        .bindTo(proxy)
                        .invokeWithArguments(args == null ? new Object[0] : args);
            }
            Class<?> returned = method.getReturnType();
            if (Mono.class.isAssignableFrom(returned)) {
                return Mono.error(new FeatureDisabledException(feature));
            }
            if (Publisher.class.isAssignableFrom(returned)) {
                return Flux.error(new FeatureDisabledException(feature));
            }
            if (CompletionStage.class.isAssignableFrom(returned)) {
                return CompletableFuture.failedFuture(new FeatureDisabledException(feature));
            }
            if ((returned == boolean.class || returned == Boolean.class)
                    && (method.getName().startsWith("isSupported") || method.getName().startsWith("supports"))) {
                return true;
            }
            throw new FeatureDisabledException(feature);
        };
        return Proxy.newProxyInstance(port.getClassLoader(), new Class<?>[]{port}, handler);
    }

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void setResourceLoader(ResourceLoader resourceLoader) {
        this.resourceLoader = resourceLoader;
    }

    @Override
    public void setBeanClassLoader(ClassLoader classLoader) {
        this.classLoader = classLoader;
    }
}
