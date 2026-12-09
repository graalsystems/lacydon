package graal.systems.app.nativeimage;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.TypeReference;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Les types que Jackson et RESTEasy lient par réflexion sur des chemins AUTHENTIFIÉS, que l'agent de traçage d'une CI
 * sans Keycloak ne joue jamais (ADR 0107 « Natif »). Mesuré le 2026-11-07 par {@code dev/smoke/smoke.sh} contre le
 * binaire : {@code GET /tenants} rendait {@code [{}]}, {@code /me} un objet vide, {@code POST /tenants} un 500
 * (« Cannot construct instance of graal.systems.core.Tenant … native image »), et la création d'un realm échouait sur
 * le mandataire RESTEasy de {@code RealmResource}.
 *
 * <ul>
 *   <li>{@code graal.systems}, {@code org.keycloak.representations} et {@code org.keycloak.json} (ses désérialiseurs,
 *       nommés par {@code @JsonDeserialize} : {@code StringListMapDeserializer} des attributs d'un utilisateur ou d'un
 *       realm), {@code org.springframework.data.domain} (les pages, sérialisées par mixins : sans réflexion, Jackson
 *       écrivait {@code PageImpl} comme un simple tableau) et {@code org.springframework.data.util}
 *       ({@code Streamable#isEmpty}, méthode par défaut appelée par réflexion), {@code com.github.fge.jsonpatch} (les
 *       opérations d'un PATCH, désérialisées par Jackson 2 : un PATCH rendait 200 sans rien écrire), {@code io.minio}
 *       (chaque {@code *Args.builder()} instancie sa classe par réflexion : « BucketExistsArgs must have no argument
 *       constructor » à la création d'un locataire) : constructeurs, méthodes et champs DÉCLARÉS ;</li>
 *   <li>{@code org.springframework.util.unit} : {@code DataSize}, dont FreeMarker appelle {@code toMegabytes()} par
 *       réflexion dans {@code job.yaml.ftl} (mesuré le 2026-11-07 : tout lancement de run en 500) ; et le type TABLEAU
 *       de chaque classe de {@code graal.systems} ({@link #registerArray}) ; et les méthodes publiques du type de
 *       chaque point d'injection {@code @Lazy} de graal ({@link #lazyInjectionTypes}) ;</li>
 *   <li>le modèle de fabric8 que graal-api lit ou écrit (mesuré le 2026-11-07, preuve Kubernetes du binaire : « Cannot
 *       construct instance of io.fabric8.kubernetes.api.model.Config … native image » à l'enregistrement de toute
 *       infrastructure par kubeconfig) : le paquet {@code io.fabric8.kubernetes.api.model} LUI-MÊME (Config du
 *       kubeconfig, Pod, ConfigMap, Secret, Service, Node, Event…) et les groupes {@code apps}, {@code batch},
 *       {@code networking}, {@code rbac}, {@code authorization}, {@code metrics} — pas les 6 000 classes des autres
 *       groupes ni les {@code *Builder}/{@code *Fluent}, que Jackson ne lie jamais ;</li>
 *   <li>{@code org.keycloak.admin.client.resource} : méthodes publiques des interfaces et leurs mandataires JDK avec
 *       {@code ResteasyClientProxy}, comme les construit {@code ProxyBuilder} de RESTEasy.</li>
 * </ul>
 * Plus large que nécessaire, et c'est voulu : un type oublié ici se voit en production, pas au build.
 */
public class BoundTypesReflectionHints implements RuntimeHintsRegistrar {

    static final List<String> JACKSON = List.of("graal/systems/", "org/keycloak/representations/", "org/keycloak/json/",
            "org/springframework/data/domain/", "org/springframework/data/util/", "com/github/fge/jsonpatch/",
            "io/minio/", "org/springframework/util/unit/",
            // La façade REST Iceberg lie requêtes et réponses du protocole par leurs CHAMPS privés (mapper d'Iceberg,
            // visibilité ANY) : sur le binaire, « Cannot construct instance of CreateNamespaceRequest » (2026-11-08).
            "org/apache/iceberg/rest/");
    static final List<String> FABRIC8_CORE = List.of("io/fabric8/kubernetes/api/model/");
    static final List<String> FABRIC8_GROUPS = List.of("io/fabric8/kubernetes/api/model/apps/",
            "io/fabric8/kubernetes/api/model/batch/", "io/fabric8/kubernetes/api/model/networking/",
            "io/fabric8/kubernetes/api/model/rbac/", "io/fabric8/kubernetes/api/model/authorization/",
            "io/fabric8/kubernetes/api/model/metrics/");
    static final List<String> KEYCLOAK_RESOURCES = List.of("org/keycloak/admin/client/resource/");
    /**
     * Ce qu'Iceberg instancie PAR SON NOM (DynConstructors/DynMethods de CatalogUtil, AwsClientFactories,
     * HttpClientProperties…) dans la façade REST de graal-api : mesuré le 2026-11-08 sur le binaire, une écriture
     * SAS vers Iceberg rendait « Cannot initialize FileIO implementation org.apache.iceberg.aws.s3.S3FileIO »
     * (ClassNotFoundException). Les FileIO, les fabriques de clients AWS, les configurations HTTP, les rapporteurs
     * de métriques.
     */
    /**
     * Caffeine 3.2 instancie ses classes de cache et de nœud GÉNÉRÉES par leur nom (LocalCacheFactory, NodeFactory :
     * Class.forName puis un constructeur trouvé par MethodHandles) ; le dépôt de métadonnées ne couvre que 3.1.x.
     * Mesuré le 2026-11-08 sur le binaire : « ClassNotFoundException: com.github.benmanes.caffeine.cache.SI » dans le
     * cache de schémas d'Iceberg (création d'une table par la façade REST).
     */
    static final List<String> CAFFEINE_GENERATED = List.of("com/github/benmanes/caffeine/cache/");
    /**
     * Le fournisseur BouncyCastle enregistre ses algorithmes par NOM de classe ({@code …$Mappings}, puis chaque SPI,
     * instanciés par réflexion) ; le dépôt de métadonnées n'a rien pour bcprov 1.86. Mesuré le 2026-11-08 sur le binaire :
     * la clé de signature de l'edge (PEM EC P-256, {@code JcaPEMKeyConverter}) « unreadable PEM », mode agent coupé,
     * {@code POST /enrollments} en 400. Asymétrique (EC, RSA…), condensés, DRBG ; pas les chiffrements symétriques.
     */
    static final List<String> BOUNCY_CASTLE_PROVIDER = List.of("org/bouncycastle/jcajce/provider/asymmetric/",
            "org/bouncycastle/jcajce/provider/digest/", "org/bouncycastle/jcajce/provider/drbg/",
            "org/bouncycastle/jcajce/provider/util/");
    static final List<String> ICEBERG_BY_NAME = List.of("org/apache/iceberg/aws/", "org/apache/iceberg/io/",
            "org/apache/iceberg/metrics/");
    static final String RESTEASY_PROXY = "org.jboss.resteasy.client.jaxrs.internal.proxy.ResteasyClientProxy";

    @Override
    public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
        for (String type : ClasspathTypes.in(classLoader, JACKSON)) {
            hints.reflection().registerType(TypeReference.of(type), MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
                    MemberCategory.INVOKE_DECLARED_METHODS, MemberCategory.ACCESS_DECLARED_FIELDS);
            if (type.startsWith("graal.systems.") || type.startsWith("org.springframework.util.unit.")) {
                // FreeMarker (les gabarits des runs) lit les modèles par getMethods() : publiques, héritées comprises.
                hints.reflection().registerType(TypeReference.of(type), MemberCategory.INVOKE_PUBLIC_METHODS);
                registerArray(hints, classLoader, type);
            }
        }
        Set<String> fabric8 = new TreeSet<>(ClasspathTypes.directlyIn(classLoader, FABRIC8_CORE));
        fabric8.addAll(ClasspathTypes.in(classLoader, FABRIC8_GROUPS));
        for (String type : fabric8) {
            if (!isBuilder(type)) {
                hints.reflection().registerType(TypeReference.of(type), MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
                        MemberCategory.INVOKE_DECLARED_METHODS, MemberCategory.ACCESS_DECLARED_FIELDS);
            }
        }
        // La version d'Iceberg (en-têtes du protocole REST) : lue dans cette ressource, absente du binaire sinon.
        hints.resources().registerPattern("iceberg-build.properties");
        // Les enregistrements Avro d'Iceberg (manifestes, listes de manifestes) : InternalReader instancie leur classe
        // par DynConstructors — (StructType) puis () — à la relecture d'une table (validation d'une écriture SAS par la
        // façade REST, 2026-11-08 : « Missing org.apache.iceberg.GenericPartitionFieldSummary(Types$StructType) »).
        registerIcebergStructLikes(hints, classLoader);
        for (String type : ClasspathTypes.in(classLoader, BOUNCY_CASTLE_PROVIDER)) {
            hints.reflection().registerType(TypeReference.of(type), MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
                    MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS);
        }
        for (String type : ClasspathTypes.directlyIn(classLoader, CAFFEINE_GENERATED)) {
            hints.reflection().registerType(TypeReference.of(type), MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
                    MemberCategory.ACCESS_DECLARED_FIELDS);
        }
        for (String type : ClasspathTypes.in(classLoader, ICEBERG_BY_NAME)) {
            hints.reflection().registerType(TypeReference.of(type), MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
                    MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS, MemberCategory.INVOKE_DECLARED_METHODS,
                    MemberCategory.INVOKE_PUBLIC_METHODS);
        }
        for (String type : ClasspathTypes.in(classLoader, KEYCLOAK_RESOURCES)) {
            hints.reflection().registerType(TypeReference.of(type), MemberCategory.INVOKE_PUBLIC_METHODS);
            try {
                if (Class.forName(type, false, classLoader).isInterface()) {
                    hints.proxies().registerJdkProxy(TypeReference.of(type), TypeReference.of(RESTEASY_PROXY));
                }
            } catch (ClassNotFoundException | LinkageError e) {
                // Une classe du paquet qui ne se charge pas ici ne sera pas non plus mandatée à l'exécution.
            }
        }
    }

    /**
     * Le type TABLEAU d'une classe de graal : Jackson le construit par réflexion en résolvant les types d'un créateur
     * (mesuré le 2026-11-07 : « Cannot reflectively instantiate the array class InfrastructureCheck$Check[] », la
     * vérification d'une infrastructure ne répondait jamais).
     */
    private static void registerArray(RuntimeHints hints, ClassLoader classLoader, String type) {
        try {
            Class<?> c = Class.forName(type, false, classLoader);
            hints.reflection().registerType(c.arrayType());
            for (Class<?> handler : jacksonHandlerTypes(c)) {
                // Jackson instancie PAR RÉFLEXION la classe que nomme @JsonSerialize/@JsonDeserialize (constructeur sans
                // argument) : mesuré le 2026-11-08, « ZoneIdSerializer.<init>() » introuvable sur le binaire, 500 sur
                // tout POST /jobs planifié (CronScheduleMixin).
                hints.reflection().registerType(handler, MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
                        MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS);
            }
            for (Class<?> lazy : lazyInjectionTypes(c)) {
                // Un mandataire CGLIB (type de classe) relaie AUSSI les méthodes non publiques, par réflexion : sur la
                // classe et ses mères (MeterRegistry#timer(Meter.Id, …), de visibilité paquet, 2026-11-07).
                for (Class<?> t = lazy; t != null && t != Object.class; t = t.getSuperclass()) {
                    hints.reflection().registerType(t, MemberCategory.INVOKE_PUBLIC_METHODS,
                            MemberCategory.INVOKE_DECLARED_METHODS);
                }
            }
        } catch (ClassNotFoundException | LinkageError e) {
            // Une classe qui ne se charge pas ici ne sera pas non plus liée à l'exécution.
        }
    }

    /**
     * Les types des points d'injection {@code @Lazy} d'une classe : Spring y injecte un mandataire qui appelle la cible
     * PAR RÉFLEXION ({@code AopUtils#invokeJoinpointUsingReflection}), méthodes que l'AOT ne déclare pas. Mesuré le
     * 2026-11-07 : {@code @Lazy MeterRegistry} de {@code RunSlaMetrics}, « Cannot reflectively invoke
     * MeterRegistry.config() » à chaque fin de run sur le binaire.
     */
    static Set<Class<?>> lazyInjectionTypes(Class<?> c) {
        Set<Class<?>> types = new java.util.LinkedHashSet<>();
        try {
            for (java.lang.reflect.Executable e : concat(c.getDeclaredConstructors(), c.getDeclaredMethods())) {
                for (java.lang.reflect.Parameter p : e.getParameters()) {
                    if (p.isAnnotationPresent(org.springframework.context.annotation.Lazy.class)) {
                        types.add(p.getType());
                    }
                }
            }
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (f.isAnnotationPresent(org.springframework.context.annotation.Lazy.class)) {
                    types.add(f.getType());
                }
            }
        } catch (LinkageError e) {
            // Signature qui ne se résout pas ici : la classe ne sera pas instanciée non plus.
        }
        return types;
    }

    /** Chaque classe concrète de {@code org.apache.iceberg} (ce paquet seul) qui implémente {@code StructLike}. */
    static void registerIcebergStructLikes(RuntimeHints hints, ClassLoader classLoader) {
        Class<?> structLike;
        try {
            structLike = Class.forName("org.apache.iceberg.StructLike", false, classLoader);
        } catch (ClassNotFoundException | LinkageError absent) {
            return;
        }
        for (String type : ClasspathTypes.directlyIn(classLoader, List.of("org/apache/iceberg/"))) {
            try {
                Class<?> c = Class.forName(type, false, classLoader);
                if (structLike.isAssignableFrom(c) && !c.isInterface() && !java.lang.reflect.Modifier.isAbstract(c.getModifiers())) {
                    hints.reflection().registerType(c, MemberCategory.INVOKE_DECLARED_CONSTRUCTORS);
                }
            } catch (ClassNotFoundException | LinkageError unloadable) {
                // Une classe qui ne se charge pas ici ne sera pas lue non plus à l'exécution.
            }
        }
    }

    /**
     * Les classes que les annotations {@code @JsonSerialize} / {@code @JsonDeserialize} d'une classe (elle, ses champs,
     * ses méthodes — les mixins de graal les portent sur des méthodes abstraites) nomment par un attribut de type
     * {@code Class} : {@code using}, {@code contentUsing}, {@code keyUsing}, {@code converter}… Jackson 2 et 3. Les
     * marqueurs « aucun » ({@code None}, {@code NoClass}, {@code Void}) sont écartés.
     */
    static Set<Class<?>> jacksonHandlerTypes(Class<?> type) {
        Set<Class<?>> handlers = new java.util.LinkedHashSet<>();
        List<java.lang.reflect.AnnotatedElement> elements = new java.util.ArrayList<>();
        elements.add(type);
        try {
            elements.addAll(List.of(type.getDeclaredFields()));
            elements.addAll(List.of(type.getDeclaredMethods()));
        } catch (LinkageError unresolvable) {
            // Une signature qui ne se résout pas ici : la classe ne sera pas liée non plus.
        }
        for (java.lang.reflect.AnnotatedElement element : elements) {
            for (java.lang.annotation.Annotation annotation : element.getDeclaredAnnotations()) {
                String name = annotation.annotationType().getName();
                if (!name.endsWith(".annotation.JsonSerialize") && !name.endsWith(".annotation.JsonDeserialize")) {
                    continue;
                }
                for (java.lang.reflect.Method attribute : annotation.annotationType().getDeclaredMethods()) {
                    if (attribute.getReturnType() != Class.class) {
                        continue;
                    }
                    try {
                        Class<?> value = (Class<?>) attribute.invoke(annotation);
                        String simple = value.getSimpleName();
                        if (value != Void.class && !simple.equals("None") && !simple.equals("NoClass")
                                && !value.isInterface() && !java.lang.reflect.Modifier.isAbstract(value.getModifiers())) {
                            handlers.add(value);
                        }
                    } catch (ReflectiveOperationException | RuntimeException ignored) {
                        // Un attribut illisible ne désigne rien qu'on puisse déclarer.
                    }
                }
            }
        }
        return handlers;
    }

    private static java.util.List<java.lang.reflect.Executable> concat(java.lang.reflect.Executable[] a,
                                                                        java.lang.reflect.Executable[] b) {
        java.util.List<java.lang.reflect.Executable> all = new java.util.ArrayList<>(List.of(a));
        all.addAll(List.of(b));
        return all;
    }

    /** Les {@code *Builder} et {@code *Fluent} de fabric8 (classes imbriquées comprises) : construits par du code. */
    static boolean isBuilder(String type) {
        String simple = type.substring(type.lastIndexOf('.') + 1);
        String outer = simple.contains("$") ? simple.substring(0, simple.indexOf('$')) : simple;
        return outer.endsWith("Builder") || outer.endsWith("Fluent");
    }
}
