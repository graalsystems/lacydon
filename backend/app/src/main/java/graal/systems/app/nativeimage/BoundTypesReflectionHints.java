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
 * The types that Jackson and RESTEasy bind by reflection on AUTHENTICATED paths, which the tracing agent of a CI
 * without Keycloak never exercises (ADR 0107 "Native"). Measured on 2026-11-07 by {@code dev/smoke/smoke.sh}
 * against the binary: {@code GET /tenants} returned {@code [{}]}, {@code /me} an empty object, {@code POST
 * /tenants} a 500 ("Cannot construct instance of graal.systems.core.Tenant … native image"), and realm creation
 * failed on the RESTEasy proxy of {@code RealmResource}.
 *
 * <ul>
 *   <li>{@code graal.systems}, {@code org.keycloak.representations} and {@code org.keycloak.json} (its
 *       deserializers, named by {@code @JsonDeserialize}: {@code StringListMapDeserializer} for the attributes
 *       of a user or a realm), {@code org.springframework.data.domain} (the pages, serialized by mixins: without
 *       reflection, Jackson wrote {@code PageImpl} as a plain array) and {@code org.springframework.data.util}
 *       ({@code Streamable#isEmpty}, a default method called by reflection), {@code com.github.fge.jsonpatch}
 *       (the operations of a PATCH, deserialized by Jackson 2: a PATCH returned 200 without writing anything),
 *       {@code io.minio} (each {@code *Args.builder()} instantiates its class by reflection: "BucketExistsArgs
 *       must have no argument constructor" at tenant creation): DECLARED constructors, methods and fields;</li>
 *   <li>{@code org.springframework.util.unit}: {@code DataSize}, whose {@code toMegabytes()} FreeMarker calls by
 *       reflection in {@code job.yaml.ftl} (measured on 2026-11-07: every run launch ended in 500); and the
 *       ARRAY type of each class of {@code graal.systems} ({@link #registerArray}); and the public methods of
 *       the type of each {@code @Lazy} injection point of graal ({@link #lazyInjectionTypes});</li>
 *   <li>the fabric8 model that graal-api reads or writes (measured on 2026-11-07, Kubernetes proof of the
 *       binary: "Cannot construct instance of io.fabric8.kubernetes.api.model.Config … native image" when
 *       registering any infrastructure by kubeconfig): the {@code io.fabric8.kubernetes.api.model} package
 *       ITSELF (Config of the kubeconfig, Pod, ConfigMap, Secret, Service, Node, Event…) and the groups {@code
 *       apps}, {@code batch}, {@code networking}, {@code rbac}, {@code authorization}, {@code metrics} — not the
 *       6,000 classes of the other groups nor the {@code *Builder}/{@code *Fluent}, which Jackson never
 *       binds;</li>
 *   <li>{@code org.keycloak.admin.client.resource}: public methods of the interfaces and their JDK proxies with
 *       {@code ResteasyClientProxy}, as RESTEasy's {@code ProxyBuilder} builds them.</li>
 * </ul>
 * Broader than necessary, and on purpose: a type forgotten here shows up in production, not at build.
 */
public class BoundTypesReflectionHints implements RuntimeHintsRegistrar {

    static final List<String> JACKSON = List.of("graal/systems/", "org/keycloak/representations/", "org/keycloak/json/",
            "org/springframework/data/domain/", "org/springframework/data/util/", "com/github/fge/jsonpatch/",
            "io/minio/", "org/springframework/util/unit/",
            // The Iceberg REST facade binds the protocol's requests and responses through their private FIELDS (Iceberg's
            // mapper, ANY visibility): on the binary, "Cannot construct instance of CreateNamespaceRequest" (2026-11-08).
            "org/apache/iceberg/rest/");
    static final List<String> FABRIC8_CORE = List.of("io/fabric8/kubernetes/api/model/");
    static final List<String> FABRIC8_GROUPS = List.of("io/fabric8/kubernetes/api/model/apps/",
            "io/fabric8/kubernetes/api/model/batch/", "io/fabric8/kubernetes/api/model/networking/",
            "io/fabric8/kubernetes/api/model/rbac/", "io/fabric8/kubernetes/api/model/authorization/",
            "io/fabric8/kubernetes/api/model/metrics/");
    static final List<String> KEYCLOAK_RESOURCES = List.of("org/keycloak/admin/client/resource/");
    /**
     * What Iceberg instantiates BY NAME (DynConstructors/DynMethods of CatalogUtil, AwsClientFactories,
     * HttpClientProperties…) in the REST facade of graal-api: measured on 2026-11-08 on the binary, a SAS
     * write to Iceberg returned "Cannot initialize FileIO implementation org.apache.iceberg.aws.s3.S3FileIO"
     * (ClassNotFoundException). The FileIOs, the AWS client factories, the HTTP configurations, the metrics
     * reporters.
     */
    /**
     * Caffeine 3.2 instantiates its GENERATED cache and node classes by name (LocalCacheFactory, NodeFactory:
     * Class.forName then a constructor found through MethodHandles); the metadata repository only covers 3.1.x.
     * Measured on 2026-11-08 on the binary: "ClassNotFoundException: com.github.benmanes.caffeine.cache.SI" in
     * Iceberg's schema cache (creating a table through the REST facade).
     */
    static final List<String> CAFFEINE_GENERATED = List.of("com/github/benmanes/caffeine/cache/");
    /**
     * The BouncyCastle provider registers its algorithms by class NAME ({@code …$Mappings}, then each SPI,
     * instantiated by reflection); the metadata repository has nothing for bcprov 1.86. Measured on 2026-11-08 on
     * the binary: the edge signing key (PEM EC P-256, {@code JcaPEMKeyConverter}) "unreadable PEM", agent mode off,
     * {@code POST /enrollments} returning 400. Asymmetric (EC, RSA…), digests, DRBG; not the symmetric ciphers.
     */
    static final List<String> BOUNCY_CASTLE_PROVIDER = List.of("org/bouncycastle/jcajce/provider/asymmetric/",
            "org/bouncycastle/jcajce/provider/digest/", "org/bouncycastle/jcajce/provider/drbg/",
            "org/bouncycastle/jcajce/provider/util/");
    static final List<String> ICEBERG_BY_NAME = List.of("org/apache/iceberg/aws/", "org/apache/iceberg/io/",
            "org/apache/iceberg/metrics/");
    static final String RESTEASY_PROXY = "org.jboss.resteasy.client.jaxrs.internal.proxy.ResteasyClientProxy";

    @Override
    public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
        // Instantiated by name by mssql-jdbc (socketFactoryClass).
        hints.reflection().registerType(TypeReference.of("graal.systems.system.sql.GuardedSocketFactory"),
                MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS);
        // Read by OracleSockets: the selector of the Oracle driver.
        for (String type : List.of("oracle.net.nt.TcpMultiplexer$LazyHolder", "oracle.net.nt.TcpMultiplexer")) {
            hints.reflection().registerType(TypeReference.of(type), MemberCategory.ACCESS_DECLARED_FIELDS);
        }
        for (String type : ClasspathTypes.in(classLoader, JACKSON)) {
            hints.reflection().registerType(TypeReference.of(type), MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
                    MemberCategory.INVOKE_DECLARED_METHODS, MemberCategory.ACCESS_DECLARED_FIELDS);
            if (type.startsWith("graal.systems.") || type.startsWith("org.springframework.util.unit.")) {
                // FreeMarker (the run templates) reads models through getMethods(): public ones, inherited included.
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
        // The Iceberg version (REST protocol headers): read from this resource, absent from the binary otherwise.
        hints.resources().registerPattern("iceberg-build.properties");
        // Iceberg's Avro records (manifests, manifest lists): InternalReader instantiates their class
        // through DynConstructors — (StructType) then () — when re-reading a table (validation of a SAS write through
        // the REST facade, 2026-11-08: "Missing org.apache.iceberg.GenericPartitionFieldSummary(Types$StructType)").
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
                // A class of the package that does not load here will not be proxied at run time either.
            }
        }
    }

    /**
     * The ARRAY type of a graal class: Jackson builds it by reflection while resolving the types of a creator
     * (measured on 2026-11-07: "Cannot reflectively instantiate the array class InfrastructureCheck$Check[]", the
     * verification of an infrastructure never answered).
     */
    private static void registerArray(RuntimeHints hints, ClassLoader classLoader, String type) {
        try {
            Class<?> c = Class.forName(type, false, classLoader);
            hints.reflection().registerType(c.arrayType());
            for (Class<?> handler : jacksonHandlerTypes(c)) {
                // Jackson instantiates BY REFLECTION the class named by @JsonSerialize/@JsonDeserialize (no-argument
                // constructor): measured on 2026-11-08, "ZoneIdSerializer.<init>()" not found on the binary, 500 on
                // every scheduled POST /jobs (CronScheduleMixin).
                hints.reflection().registerType(handler, MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
                        MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS);
            }
            for (Class<?> lazy : lazyInjectionTypes(c)) {
                // A CGLIB proxy (class type) ALSO relays non-public methods, by reflection: on the
                // class and its parents (MeterRegistry#timer(Meter.Id, …), package visibility, 2026-11-07).
                for (Class<?> t = lazy; t != null && t != Object.class; t = t.getSuperclass()) {
                    hints.reflection().registerType(t, MemberCategory.INVOKE_PUBLIC_METHODS,
                            MemberCategory.INVOKE_DECLARED_METHODS);
                }
            }
        } catch (ClassNotFoundException | LinkageError e) {
            // A class that does not load here will not be bound at run time either.
        }
    }

    /**
     * The types of the {@code @Lazy} injection points of a class: Spring injects there a proxy that calls the target
     * BY REFLECTION ({@code AopUtils#invokeJoinpointUsingReflection}), methods that AOT does not declare. Measured
     * on 2026-11-07: {@code @Lazy MeterRegistry} of {@code RunSlaMetrics}, "Cannot reflectively invoke
     * MeterRegistry.config()" at every run end on the binary.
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
            // Signature that does not resolve here: the class will not be instantiated either.
        }
        return types;
    }

    /** Each concrete class of {@code org.apache.iceberg} (this package only) that implements {@code StructLike}. */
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
                // A class that does not load here will not be read at run time either.
            }
        }
    }

    /**
     * The classes that the {@code @JsonSerialize} / {@code @JsonDeserialize} annotations of a class (itself, its
     * fields, its methods — graal's mixins carry them on abstract methods) name through an attribute of type
     * {@code Class}: {@code using}, {@code contentUsing}, {@code keyUsing}, {@code converter}… Jackson 2 and 3. The
     * "none" markers ({@code None}, {@code NoClass}, {@code Void}) are discarded.
     */
    static Set<Class<?>> jacksonHandlerTypes(Class<?> type) {
        Set<Class<?>> handlers = new java.util.LinkedHashSet<>();
        List<java.lang.reflect.AnnotatedElement> elements = new java.util.ArrayList<>();
        elements.add(type);
        try {
            elements.addAll(List.of(type.getDeclaredFields()));
            elements.addAll(List.of(type.getDeclaredMethods()));
        } catch (LinkageError unresolvable) {
            // A signature that does not resolve here: the class will not be bound either.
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
                        // An unreadable attribute designates nothing that could be declared.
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

    /** The {@code *Builder} and {@code *Fluent} of fabric8 (nested classes included): built by code. */
    static boolean isBuilder(String type) {
        String simple = type.substring(type.lastIndexOf('.') + 1);
        String outer = simple.contains("$") ? simple.substring(0, simple.indexOf('$')) : simple;
        return outer.endsWith("Builder") || outer.endsWith("Fluent");
    }
}
