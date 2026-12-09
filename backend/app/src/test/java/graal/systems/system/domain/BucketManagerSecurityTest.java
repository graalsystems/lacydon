package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.Bucket;
import graal.systems.system.LowCodeCredentials;
import graal.systems.system.S3Uri;
import graal.systems.system.adapter.BucketRepositoryAdapter;
import graal.systems.system.adapter.SearchOperationAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.lang.reflect.Constructor;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Revue de contrôle du 2026-09-30 (fix/lowcode-definition-2), points 1 et 2 : ce qu'un PATCH de bucket
 * ne peut plus faire. Un droit {@code /bucket/edit} ne suffit ni à réécrire les identifiants de secrets
 * d'un bucket (point 1), ni à désigner le projet qui reçoit ses clés (point 2).
 */
class BucketManagerSecurityTest {

    private static final String PROJECT = "projet-cible";

    private final Tenant tenant = new Tenant();
    private BucketManager manager;
    private BucketRepositoryAdapter repository;
    private RbacService rbac;

    @BeforeEach
    void before() throws Exception {
        this.tenant.setId("energie-demo");
        Constructor<?> constructor = BucketManager.class.getDeclaredConstructors()[0];
        Object[] arguments = new Object[constructor.getParameterCount()];
        for (int i = 0; i < arguments.length; i++) {
            arguments[i] = Mockito.mock(constructor.getParameterTypes()[i]);
        }
        this.manager = (BucketManager) constructor.newInstance(arguments);
        this.repository = find(arguments, BucketRepositoryAdapter.class);
        this.rbac = find(arguments, RbacService.class);
        // Droit sur le BUCKET accordé ; droit /project/edit sur le projet visé REFUSÉ.
        Mockito.when(this.rbac.doIfPermission(ArgumentMatchers.any(), ArgumentMatchers.eq("bucket"), ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString(), ArgumentMatchers.<Mono<Object>>any())).thenAnswer(a -> a.getArgument(4));
        Mockito.when(this.rbac.doIfPermission(ArgumentMatchers.any(), ArgumentMatchers.eq("project"), ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString(), ArgumentMatchers.<Mono<Object>>any())).thenReturn(Mono.error(new IllegalStateException("/project/edit refusé")));
        // ADR 0096 : le droit de CRÉER (locataire, ou projet rattaché) accordé ; le rattachement reste refusé.
        Mockito.when(this.rbac.doIfAnyPermissions(ArgumentMatchers.any(), ArgumentMatchers.anyList(), ArgumentMatchers.<Mono<Object>>any()))
                .thenAnswer(a -> a.getArgument(2));
        Mockito.when(this.repository.updateBucket(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(a -> Mono.just(a.getArgument(1)));
        Mockito.when(find(arguments, SearchOperationAdapter.class).update(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
    }

    @Test
    @DisplayName("point 1 : un PATCH qui réécrit uri.access_key (l'identifiant d'un secret) → 400 BUCKET_IMMUTABLE, rien n'est écrit")
    void accessKeyCannotBeRewritten() {
        Bucket before = bucket("secret-a", "secret-b", "http://rgw", Map.of());
        Bucket after = bucket("secret-d-un-autre-bucket", "secret-b", "http://rgw", Map.of());

        assertThatThrownBy(() -> this.manager.updateBucket(this.tenant, before, after).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("BUCKET_IMMUTABLE");
        Mockito.verify(this.repository, Mockito.never()).updateBucket(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("point 1 : ni uri.secret_key, ni uri.path ne changent")
    void secretKeyAndPathCannotBeRewritten() {
        Bucket before = bucket("secret-a", "secret-b", "http://rgw", Map.of());
        assertThatThrownBy(() -> this.manager.updateBucket(this.tenant, before, bucket("secret-a", "secret-x", "http://rgw", Map.of())).block())
                .hasMessageContaining("BUCKET_IMMUTABLE");
        Bucket otherPath = bucket("secret-a", "secret-b", "http://rgw", Map.of());
        otherPath.getUri().setPath("s3://un-autre");
        assertThatThrownBy(() -> this.manager.updateBucket(this.tenant, before, otherPath).block())
                .hasMessageContaining("BUCKET_IMMUTABLE");
    }

    @Test
    @DisplayName("bucket managé : l'infrastructure qui le porte ne change pas par PATCH (sa suppression y viserait un bucket homonyme) ; ses quotas, si")
    void managedBucketInfrastructureCannotBeRewritten() {
        Bucket before = managed("infra-a", 100);
        assertThatThrownBy(() -> this.manager.updateBucket(this.tenant, before, managed("infra-b", 100)).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("BUCKET_IMMUTABLE");
        Mockito.verify(this.repository, Mockito.never()).updateBucket(ArgumentMatchers.any(), ArgumentMatchers.any());

        Bucket resized = managed("infra-a", 200);
        assertThat(this.manager.updateBucket(this.tenant, before, resized).block()).isSameAs(resized);
    }

    private static Bucket managed(String infrastructureId, long maxSize) {
        graal.systems.system.ManagedS3Uri uri = new graal.systems.system.ManagedS3Uri();
        uri.setPath("s3://energie-demo-managed");
        uri.setInfrastructureId(infrastructureId);
        uri.setAccessKey("secret-a");
        uri.setSecretKey("secret-b");
        uri.setMaxSize(maxSize);
        Bucket bucket = new Bucket();
        bucket.setId("bucket-id");
        bucket.setUri(uri);
        bucket.setLabels(new HashMap<>());
        return bucket;
    }

    @Test
    @DisplayName("l'endpoint reste modifiable (le seed le répare), avec le seul droit sur le bucket")
    void endpointCanStillChange() {
        Bucket before = bucket("secret-a", "secret-b", "http://ancien", Map.of());
        Bucket after = bucket("secret-a", "secret-b", "http://nouveau", Map.of());

        assertThat(this.manager.updateBucket(this.tenant, before, after).block()).isSameAs(after);
    }

    @Test
    @DisplayName("point 2 : poser le label de projet par PATCH exige /project/edit sur ce projet → refusé, rien n'est écrit")
    void projectLabelNeedsProjectEditOnUpdate() {
        Bucket before = bucket("secret-a", "secret-b", "http://rgw", Map.of());
        Bucket after = bucket("secret-a", "secret-b", "http://rgw", Map.of(LowCodeCredentials.PROJECT_LABEL, PROJECT));

        assertThatThrownBy(() -> this.manager.updateBucket(this.tenant, before, after).block()).hasMessageContaining("/project/edit");
        Mockito.verify(this.rbac).doIfPermission(ArgumentMatchers.eq(this.tenant), ArgumentMatchers.eq("project"), ArgumentMatchers.eq(PROJECT),
                ArgumentMatchers.eq("/project/edit"), ArgumentMatchers.<Mono<Object>>any());
        Mockito.verify(this.repository, Mockito.never()).updateBucket(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("point 2 : un label de projet inchangé ne redemande rien")
    void unchangedProjectLabelIsFree() {
        Map<String, String> labels = Map.of(LowCodeCredentials.PROJECT_LABEL, PROJECT);
        Bucket after = bucket("secret-a", "secret-b", "http://nouveau", labels);

        assertThat(this.manager.updateBucket(this.tenant, bucket("secret-a", "secret-b", "http://rgw", labels), after).block()).isSameAs(after);
    }

    @Test
    @DisplayName("point 2 : créer un bucket qui porte déjà le label de projet exige /project/edit sur ce projet")
    void projectLabelNeedsProjectEditOnCreate() {
        Bucket bucket = bucket(null, null, "http://rgw", Map.of(LowCodeCredentials.PROJECT_LABEL, PROJECT));

        assertThatThrownBy(() -> this.manager.createBucket(this.tenant, bucket).block()).hasMessageContaining("/project/edit");
        Mockito.verify(this.repository, Mockito.never()).createBucket(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    private static Bucket bucket(String accessKeyId, String secretKeyId, String endpoint, Map<String, String> labels) {
        S3Uri uri = new S3Uri();
        uri.setPath("s3://energie-demo");
        uri.setEndpoint(endpoint);
        uri.setAccessKey(accessKeyId);
        uri.setSecretKey(secretKeyId);
        Bucket bucket = new Bucket();
        bucket.setId("bucket-id");
        bucket.setUri(uri);
        bucket.setLabels(new HashMap<>(labels));
        return bucket;
    }

    private static <T> T find(Object[] arguments, Class<T> type) {
        for (Object argument : arguments) {
            if (type.isInstance(argument)) {
                return type.cast(argument);
            }
        }
        throw new IllegalStateException(type + " absent du constructeur de BucketManager");
    }
}
