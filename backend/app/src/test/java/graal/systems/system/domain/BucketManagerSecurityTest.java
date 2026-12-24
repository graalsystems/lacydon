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
 * Control review of 2026-09-30 (fix/lowcode-definition-2), items 1 and 2: what a bucket PATCH
 * can no longer do. A {@code /bucket/edit} permission is enough neither to rewrite a bucket's secret ids
 * (item 1), nor to designate the project that receives its keys (item 2).
 */
class BucketManagerSecurityTest {

    private static final String PROJECT = "project-target";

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
        // Permission on the BUCKET granted; /project/edit permission on the targeted project REFUSED.
        Mockito.when(this.rbac.doIfPermission(ArgumentMatchers.any(), ArgumentMatchers.eq("bucket"), ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString(), ArgumentMatchers.<Mono<Object>>any())).thenAnswer(a -> a.getArgument(4));
        Mockito.when(this.rbac.doIfPermission(ArgumentMatchers.any(), ArgumentMatchers.eq("project"), ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString(), ArgumentMatchers.<Mono<Object>>any())).thenReturn(Mono.error(new IllegalStateException("/project/edit refused")));
        // ADR 0096: the right to CREATE (tenant, or attached project) granted; the attachment remains refused.
        Mockito.when(this.rbac.doIfAnyPermissions(ArgumentMatchers.any(), ArgumentMatchers.anyList(), ArgumentMatchers.<Mono<Object>>any()))
                .thenAnswer(a -> a.getArgument(2));
        Mockito.when(this.repository.updateBucket(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(a -> Mono.just(a.getArgument(1)));
        Mockito.when(find(arguments, SearchOperationAdapter.class).update(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
    }

    @Test
    @DisplayName("point 1: a PATCH that rewrites uri.access_key (the identifier of a secret) → 400 BUCKET_IMMUTABLE, nothing is written")
    void accessKeyCannotBeRewritten() {
        Bucket before = bucket("secret-a", "secret-b", "http://rgw", Map.of());
        Bucket after = bucket("secret-of-another-bucket", "secret-b", "http://rgw", Map.of());

        assertThatThrownBy(() -> this.manager.updateBucket(this.tenant, before, after).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("BUCKET_IMMUTABLE");
        Mockito.verify(this.repository, Mockito.never()).updateBucket(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("point 1: neither uri.secret_key nor uri.path change")
    void secretKeyAndPathCannotBeRewritten() {
        Bucket before = bucket("secret-a", "secret-b", "http://rgw", Map.of());
        assertThatThrownBy(() -> this.manager.updateBucket(this.tenant, before, bucket("secret-a", "secret-x", "http://rgw", Map.of())).block())
                .hasMessageContaining("BUCKET_IMMUTABLE");
        Bucket otherPath = bucket("secret-a", "secret-b", "http://rgw", Map.of());
        otherPath.getUri().setPath("s3://another");
        assertThatThrownBy(() -> this.manager.updateBucket(this.tenant, before, otherPath).block())
                .hasMessageContaining("BUCKET_IMMUTABLE");
    }

    @Test
    @DisplayName("managed bucket: the infrastructure that carries it does not change by PATCH (its deletion would target a bucket of the same name there); its quotas do")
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
    @DisplayName("the endpoint remains modifiable (the seed repairs it), with the permission on the bucket only")
    void endpointCanStillChange() {
        Bucket before = bucket("secret-a", "secret-b", "http://old", Map.of());
        Bucket after = bucket("secret-a", "secret-b", "http://new", Map.of());

        assertThat(this.manager.updateBucket(this.tenant, before, after).block()).isSameAs(after);
    }

    @Test
    @DisplayName("point 2: setting the project label through PATCH requires /project/edit on that project → refused, nothing is written")
    void projectLabelNeedsProjectEditOnUpdate() {
        Bucket before = bucket("secret-a", "secret-b", "http://rgw", Map.of());
        Bucket after = bucket("secret-a", "secret-b", "http://rgw", Map.of(LowCodeCredentials.PROJECT_LABEL, PROJECT));

        assertThatThrownBy(() -> this.manager.updateBucket(this.tenant, before, after).block()).hasMessageContaining("/project/edit");
        Mockito.verify(this.rbac).doIfPermission(ArgumentMatchers.eq(this.tenant), ArgumentMatchers.eq("project"), ArgumentMatchers.eq(PROJECT),
                ArgumentMatchers.eq("/project/edit"), ArgumentMatchers.<Mono<Object>>any());
        Mockito.verify(this.repository, Mockito.never()).updateBucket(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("point 2: an unchanged project label asks for nothing again")
    void unchangedProjectLabelIsFree() {
        Map<String, String> labels = Map.of(LowCodeCredentials.PROJECT_LABEL, PROJECT);
        Bucket after = bucket("secret-a", "secret-b", "http://new", labels);

        assertThat(this.manager.updateBucket(this.tenant, bucket("secret-a", "secret-b", "http://rgw", labels), after).block()).isSameAs(after);
    }

    @Test
    @DisplayName("point 2: creating a bucket that already carries the project label requires /project/edit on that project")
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
        throw new IllegalStateException(type + " missing from the BucketManager constructor");
    }
}
