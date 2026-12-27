package graal.systems.app.nativeimage;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import org.junit.jupiter.api.Test;

import java.util.List;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.RealmRepresentation;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.TypeReference;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;
import org.springframework.core.io.support.SpringFactoriesLoader;

import static org.assertj.core.api.Assertions.assertThat;

class BoundTypesReflectionHintsTest {

    private final RuntimeHints hints = new RuntimeHints();

    BoundTypesReflectionHintsTest() {
        new BoundTypesReflectionHints().registerHints(this.hints, getClass().getClassLoader());
    }

    @Test
    void theTypesJacksonBindsOnAuthenticatedPathsAreDeclared() {
        // The types of the reds of 2026-11-07 (GET/POST /tenants; creation of a realm and reading of a user; pages).
        for (Class<?> type : new Class<?>[]{Tenant.class, RealmRepresentation.class,
                org.keycloak.json.StringListMapDeserializer.class, org.springframework.data.domain.PageImpl.class,
                org.springframework.data.util.Streamable.class, com.github.fge.jsonpatch.AddOperation.class,
                io.minio.BucketExistsArgs.class}) {
            assertThat(RuntimeHintsPredicates.reflection().onType(type)
                    .withMemberCategories(MemberCategory.INVOKE_DECLARED_CONSTRUCTORS, MemberCategory.INVOKE_DECLARED_METHODS,
                            MemberCategory.ACCESS_DECLARED_FIELDS)).as(type.getName()).accepts(this.hints);
        }
    }

    @Test
    void theFabric8ModelGraalApiReadsIsDeclaredButNotItsBuildersNorTheOtherGroups() {
        // The red of 2026-11-07: the kubeconfig of an infrastructure (Config), then what the scheduler reads and writes.
        for (Class<?> type : new Class<?>[]{io.fabric8.kubernetes.api.model.Config.class,
                io.fabric8.kubernetes.api.model.Pod.class, io.fabric8.kubernetes.api.model.batch.v1.Job.class,
                io.fabric8.kubernetes.api.model.apps.Deployment.class,
                io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy.class,
                io.fabric8.kubernetes.api.model.authorization.v1.SelfSubjectAccessReview.class}) {
            assertThat(RuntimeHintsPredicates.reflection().onType(type)
                    .withMemberCategories(MemberCategory.INVOKE_DECLARED_CONSTRUCTORS, MemberCategory.INVOKE_DECLARED_METHODS,
                            MemberCategory.ACCESS_DECLARED_FIELDS)).as(type.getName()).accepts(this.hints);
        }
        assertThat(RuntimeHintsPredicates.reflection().onType(io.fabric8.kubernetes.api.model.PodBuilder.class)).rejects(this.hints);
        assertThat(this.hints.reflection().typeHints().map(h -> h.getType().getName()))
                .noneMatch(n -> n.startsWith("io.fabric8.kubernetes.api.model.gatewayapi."));
        assertThat(BoundTypesReflectionHints.isBuilder("io.fabric8.kubernetes.api.model.PodSpecFluent$ContainersNested")).isTrue();
        assertThat(BoundTypesReflectionHints.isBuilder("io.fabric8.kubernetes.api.model.PodSpec")).isFalse();
    }

    @Test
    void whatTheRunLaunchAndTheInfrastructureCheckNeedIsDeclared() {
        // The reds of 2026-11-07, Kubernetes proof of the binary: array resolved by Jackson, DataSize read by FreeMarker.
        assertThat(RuntimeHintsPredicates.reflection().onType(graal.systems.system.InfrastructureCheck.Check[].class))
                .accepts(this.hints);
        assertThat(RuntimeHintsPredicates.reflection().onMethodInvocation(org.springframework.util.unit.DataSize.class,
                "toMegabytes")).accepts(this.hints);
        assertThat(RuntimeHintsPredicates.reflection().onMethodInvocation(graal.systems.system.InstanceType.class,
                "getMemory")).accepts(this.hints);
        // @Lazy MeterRegistry of RunSlaMetrics: the lazy proxy calls config() by reflection.
        assertThat(BoundTypesReflectionHints.lazyInjectionTypes(graal.systems.system.domain.RunSlaMetrics.class))
                .contains(io.micrometer.core.instrument.MeterRegistry.class);
        assertThat(RuntimeHintsPredicates.reflection().onMethodInvocation(io.micrometer.core.instrument.MeterRegistry.class,
                "config")).accepts(this.hints);
        assertThat(RuntimeHintsPredicates.reflection().onType(io.micrometer.core.instrument.MeterRegistry.class)
                .withMemberCategories(MemberCategory.INVOKE_DECLARED_METHODS)).as("timer(Meter.Id, …), package visibility")
                .accepts(this.hints);
    }

    @Test
    void theSerializersNamedByJacksonAnnotationsCanBeInstantiated() throws Exception {
        // CronScheduleMixin (annotated abstract methods): 500 on a scheduled POST /jobs before this fix (2026-11-08).
        assertThat(BoundTypesReflectionHints.jacksonHandlerTypes(graal.systems.system.json.CronScheduleMixin.class))
                .contains(tools.jackson.databind.ext.javatime.ser.ZoneIdSerializer.class,
                        graal.systems.core.json.ZoneIdDeserializer.class);
        assertThat(RuntimeHintsPredicates.reflection().onConstructorInvocation(
                tools.jackson.databind.ext.javatime.ser.ZoneIdSerializer.class.getDeclaredConstructor())).accepts(this.hints);
    }

    @Test
    void whatIcebergLoadsByNameIsDeclared() throws Exception {
        // The Iceberg REST façade of graal-api: CatalogUtil.loadFileIO("org.apache.iceberg.aws.s3.S3FileIO") (2026-11-08).
        Class<?> s3FileIo = Class.forName("org.apache.iceberg.aws.s3.S3FileIO");
        assertThat(RuntimeHintsPredicates.reflection().onConstructorInvocation(s3FileIo.getDeclaredConstructor()))
                .accepts(this.hints);
        assertThat(RuntimeHintsPredicates.reflection().onType(Class.forName("org.apache.iceberg.aws.AwsClientFactories")))
                .accepts(this.hints);
        assertThat(RuntimeHintsPredicates.reflection().onType(Class.forName("org.apache.iceberg.metrics.LoggingMetricsReporter")))
                .accepts(this.hints);
        // The protocol requests, bound by their fields (CreateNamespaceRequest, 2026-11-08).
        assertThat(RuntimeHintsPredicates.reflection().onType(org.apache.iceberg.rest.requests.CreateNamespaceRequest.class)
                .withMemberCategories(MemberCategory.INVOKE_DECLARED_CONSTRUCTORS, MemberCategory.ACCESS_DECLARED_FIELDS))
                .accepts(this.hints);
        assertThat(RuntimeHintsPredicates.resource().forResource("iceberg-build.properties")).accepts(this.hints);
        // The Avro records of manifests: InternalReader, (StructType) then () (2026-11-08).
        Class<?> summary = Class.forName("org.apache.iceberg.GenericPartitionFieldSummary");
        assertThat(RuntimeHintsPredicates.reflection().onType(summary)
                .withMemberCategories(MemberCategory.INVOKE_DECLARED_CONSTRUCTORS)).accepts(this.hints);
        assertThat(RuntimeHintsPredicates.reflection().onType(Class.forName("org.apache.iceberg.GenericManifestFile"))
                .withMemberCategories(MemberCategory.INVOKE_DECLARED_CONSTRUCTORS)).accepts(this.hints);
        // Iceberg's schema cache: Caffeine 3.2 loads the generated class "SI" by its name (2026-11-08).
        assertThat(RuntimeHintsPredicates.reflection().onType(Class.forName("com.github.benmanes.caffeine.cache.SI"))
                .withMemberCategories(MemberCategory.INVOKE_DECLARED_CONSTRUCTORS)).accepts(this.hints);
    }

    @Test
    void theFieldsReadInTheOracleDriverAreDeclared() throws Exception {
        ClassLoader loader = getClass().getClassLoader();
        assertThat(RuntimeHintsPredicates.reflection().onFieldAccess(
                Class.forName("oracle.net.nt.TcpMultiplexer$LazyHolder", false, loader), "INSTANCE")).accepts(this.hints);
        assertThat(RuntimeHintsPredicates.reflection().onFieldAccess(
                Class.forName("oracle.net.nt.TcpMultiplexer", false, loader), "selector")).accepts(this.hints);
    }

    @Test
    void theBouncyCastleAlgorithmsTheEdgeKeyNeedsAreDeclared() throws Exception {
        // EdgeKeys.parsePrivateKey: EC$Mappings then KeyFactorySpi$EC, loaded by their name (2026-11-08).
        for (String name : List.of("org.bouncycastle.jcajce.provider.asymmetric.EC$Mappings",
                "org.bouncycastle.jcajce.provider.asymmetric.ec.KeyFactorySpi$EC",
                "org.bouncycastle.jcajce.provider.digest.SHA256$Mappings")) {
            assertThat(RuntimeHintsPredicates.reflection().onType(Class.forName(name))
                    .withMemberCategories(MemberCategory.INVOKE_DECLARED_CONSTRUCTORS)).as(name).accepts(this.hints);
        }
    }

    @Test
    void theKeycloakAdminResourcesHaveTheirResteasyProxy() throws Exception {
        assertThat(RuntimeHintsPredicates.proxies().forInterfaces(RealmResource.class,
                Class.forName(BoundTypesReflectionHints.RESTEASY_PROXY))).accepts(this.hints);
    }

    @Test
    void generatedClassesAreLeftOut() {
        assertThat(this.hints.reflection().typeHints().map(h -> h.getType().getName()))
                .noneMatch(n -> n.contains("__") || n.contains("$$"))
                .anyMatch(n -> n.equals(TypeReference.of(Tenant.class).getName()));
    }

    @Test
    void theRegistrarIsTheOneTheAotLoads() {
        assertThat(SpringFactoriesLoader.forResourceLocation("META-INF/spring/aot.factories")
                .load(RuntimeHintsRegistrar.class))
                .anyMatch(BoundTypesReflectionHints.class::isInstance);
    }
}
