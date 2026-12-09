package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.system.Bucket;
import graal.systems.system.Infrastructure;
import graal.systems.system.ManagedBucketStorage;
import graal.systems.system.ManagedS3Uri;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Le bucket géré sur un RGW Ceph (2026-10-30), contre {@link FakeRgw} : un RGW en mémoire, à état, dont le S3 n'accepte
 * que des requêtes signées par une clé connue. Prouve la LOGIQUE (utilisateur dédié aux clés du bucket, propriétaire du
 * bucket, preuve signée, retrait sur échec, erreurs nommées, pas de rotation, idempotence, boundedElastic), pas le
 * dialecte du RGW : non vérifié contre un vrai RGW.
 */
class CephManagedBucketInfrastructureAdapterTest {

    private static final String ACCESS = "t1-b1";
    private static final String SECRET = "s".repeat(60);
    private static final String UID = "mb-t1-b1";

    private final Tenant tenant = new Tenant();
    private final InfrastructureRepositoryAdapter infrastructures = Mockito.mock(InfrastructureRepositoryAdapter.class);
    private final CephManagedBucketInfrastructureAdapter adapter = new CephManagedBucketInfrastructureAdapter(this.infrastructures);
    private final FakeRgw rgw = new FakeRgw();
    private Infrastructure infrastructure;

    @BeforeEach
    void before() {
        this.tenant.setId("t1");
        this.infrastructure = new Infrastructure();
        this.infrastructure.setId("infra-ceph");
        Metadata metadata = new Metadata();
        metadata.set(ManagedBucketStorage.TYPE, "ceph");
        metadata.set(ManagedBucketStorage.ENDPOINT, "http://rgw.test");
        metadata.set(ManagedBucketStorage.ACCESS_ID, "rgw-admin");
        metadata.set(ManagedBucketStorage.ACCESS_SECRET, "rgw-admin-secret-for-tests");
        this.infrastructure.setMetadata(metadata);
        Mockito.when(this.infrastructures.findInfrastructureById(this.tenant, "infra-ceph")).thenAnswer(i -> Mono.just(this.infrastructure));
        this.adapter.setConnections(this.rgw);
    }

    @AfterEach
    void after() {
        this.adapter.close();
    }

    private static Bucket bucket() {
        ManagedS3Uri uri = new ManagedS3Uri();
        uri.setPath("s3://b1");
        uri.setInfrastructureId("infra-ceph");
        Bucket bucket = new Bucket();
        bucket.setId("b1");
        bucket.setUri(uri);
        return bucket;
    }

    private static Secret secret(String clear) {
        Secret secret = new Secret();
        secret.setData(Base64.getEncoder().encodeToString(clear.getBytes(StandardCharsets.UTF_8)));
        return secret;
    }

    private Bucket create() {
        return this.adapter.createManagedBucket(this.tenant, bucket(), secret(ACCESS), secret(SECRET)).block();
    }

    private static Consumer<InternalException> code(String code, String... inMessage) {
        return e -> {
            assertThat(e.getError().getCode()).as(e.getError().getMessage()).isEqualTo(code);
            if (inMessage.length > 0) {
                assertThat(e.getError().getMessage()).contains(inMessage);
            }
        };
    }

    @Test
    @DisplayName("un utilisateur RGW dédié porte LES clés du bucket, possède le bucket, et la preuve signée est faite")
    void createsADedicatedUserOwningTheBucket() {
        assertThat(create()).isNotNull();

        assertThat(this.rgw.users).containsExactly(java.util.Map.entry(UID, new FakeRgw.Key(ACCESS, SECRET)));
        assertThat(this.rgw.maxBuckets).containsEntry(UID, "1");
        assertThat(this.rgw.buckets).containsExactly(java.util.Map.entry("b1", UID));
        assertThat(this.rgw.calls).containsSubsequence("createUser " + UID, "s3:createBucket b1", "s3:headBucket b1");
        assertThat(this.rgw.adminEndpoints).containsOnly("http://rgw.test as rgw-admin");
        // OkHttp et join() : jamais sur le fil de l'appelant, toujours sur boundedElastic.
        assertThat(this.rgw.threads).isNotEmpty().allMatch(t -> t.startsWith("boundedElastic"));
    }

    @Test
    @DisplayName("une administration qui répond 2xx sans rien faire : 400 nommé, rien ne reste (leçon SeaweedFS)")
    void anAdministrationThatDoesNothingIsCaught() {
        this.rgw.mode = FakeRgw.Mode.ADMIN_NOOP;

        assertThatThrownBy(this::create).isInstanceOfSatisfying(InternalException.class,
                code("BUCKET_STORAGE_REFUSED", "InvalidAccessKeyId", "403", "b1"));
        assertThat(this.rgw.users).isEmpty();
        assertThat(this.rgw.buckets).isEmpty();
    }

    @Test
    @DisplayName("la preuve HeadBucket refusée : le bucket ET l'utilisateur sont retirés, 400 nommé")
    void aRefusedProofRollsBack() {
        this.rgw.mode = FakeRgw.Mode.HEAD_DENIED;

        assertThatThrownBy(this::create).isInstanceOfSatisfying(InternalException.class,
                code("BUCKET_STORAGE_REFUSED", "HeadBucket", "403", "b1"));
        assertThat(this.rgw.users).isEmpty();
        assertThat(this.rgw.buckets).isEmpty();
        assertThat(this.rgw.calls).contains("removeBucket b1", "removeUser " + UID);
    }

    @Test
    @DisplayName("pas d'API /admin à l'endpoint (MinIO, SeaweedFS) : 400 qui nomme custom-blob-storage-type, pas un succès")
    void noAdministrationApiIsNamed() {
        this.rgw.mode = FakeRgw.Mode.ADMIN_ABSENT;

        assertThatThrownBy(this::create).isInstanceOfSatisfying(InternalException.class,
                code("BUCKET_STORAGE_REFUSED", "no RGW administration API", "infra-ceph", ManagedBucketStorage.TYPE));
        assertThat(this.rgw.calls).noneMatch(c -> c.startsWith("s3:"));
    }

    @Test
    @DisplayName("clés d'administration sans caps : 400 nommé avec l'indice des caps, aucune requête S3")
    void forbiddenAdministrationIsNamed() {
        this.rgw.mode = FakeRgw.Mode.ADMIN_FORBIDDEN;

        assertThatThrownBy(this::create).isInstanceOfSatisfying(InternalException.class,
                code("BUCKET_STORAGE_REFUSED", "AccessDenied", "users=*;buckets=*"));
        assertThat(this.rgw.calls).noneMatch(c -> c.startsWith("s3:"));
    }

    @Test
    @DisplayName("RGW injoignable : 503 SERVICE_UNAVAILABLE, pas un 500 ni le message du client")
    void anOutageIs503() {
        this.rgw.mode = FakeRgw.Mode.ADMIN_DOWN;

        assertThatThrownBy(this::create).isInstanceOfSatisfying(InternalException.class,
                code("SERVICE_UNAVAILABLE", "infra-ceph"));
    }

    @Test
    @DisplayName("S3 injoignable après la création de l'utilisateur : 503, et l'utilisateur est retiré")
    void anS3OutageRollsTheUserBack() {
        this.rgw.mode = FakeRgw.Mode.S3_DOWN;

        assertThatThrownBy(this::create).isInstanceOfSatisfying(InternalException.class, code("SERVICE_UNAVAILABLE"));
        assertThat(this.rgw.users).isEmpty();
    }

    @Test
    @DisplayName("relance : un utilisateur qui porte déjà CES clés et son bucket sont gardés, aucune clé réécrite")
    void aRetryKeepsUserAndBucket() {
        create();
        this.rgw.calls.clear();

        create();

        assertThat(this.rgw.users).containsExactly(java.util.Map.entry(UID, new FakeRgw.Key(ACCESS, SECRET)));
        assertThat(this.rgw.buckets).containsExactly(java.util.Map.entry("b1", UID));
        assertThat(this.rgw.calls).noneMatch(c -> c.startsWith("remove") || c.startsWith("modify") || c.startsWith("createS3Credential"));
    }

    @Test
    @DisplayName("un utilisateur au même uid avec d'AUTRES clés : refus nommé, il n'est ni modifié ni supprimé")
    void aUserWithOtherKeysIsNeverTouched() {
        this.rgw.users.put(UID, new FakeRgw.Key("autre", "autre-secret"));

        assertThatThrownBy(this::create).isInstanceOfSatisfying(InternalException.class,
                code("BUCKET_STORAGE_REFUSED", "UserAlreadyExists", UID));
        assertThat(this.rgw.users).containsEntry(UID, new FakeRgw.Key("autre", "autre-secret"));
        assertThat(this.rgw.calls).noneMatch(c -> c.startsWith("remove"));
    }

    @Test
    @DisplayName("un bucket du même nom à un AUTRE propriétaire : refusé, il reste intact, notre utilisateur part")
    void aForeignBucketIsRefused() {
        this.rgw.buckets.put("b1", "quelqu-un-d-autre");

        assertThatThrownBy(this::create).isInstanceOfSatisfying(InternalException.class,
                code("BUCKET_STORAGE_REFUSED", "BucketAlreadyExists"));
        assertThat(this.rgw.buckets).containsExactly(java.util.Map.entry("b1", "quelqu-un-d-autre"));
        assertThat(this.rgw.users).isEmpty();
    }

    @Test
    @DisplayName("suppression : bucket (avec ses objets) puis utilisateur, sur boundedElastic ; rejouée, elle aboutit")
    void deleteRemovesBucketThenUserIdempotently() {
        create();
        this.rgw.threads.clear();

        this.adapter.deleteManagedBucket(this.tenant, bucket()).block();
        assertThat(this.rgw.users).isEmpty();
        assertThat(this.rgw.buckets).isEmpty();
        assertThat(this.rgw.calls).containsSubsequence("removeBucket b1", "removeUser " + UID);
        assertThat(this.rgw.threads).isNotEmpty().allMatch(t -> t.startsWith("boundedElastic"));

        this.adapter.deleteManagedBucket(this.tenant, bucket()).block();
    }

    @Test
    @DisplayName("suppression pendant une panne : 503, pour que la ligne reste et qu'on puisse rejouer")
    void deleteDuringAnOutageIs503() {
        create();
        this.rgw.mode = FakeRgw.Mode.ADMIN_DOWN;

        assertThatThrownBy(() -> this.adapter.deleteManagedBucket(this.tenant, bucket()).block())
                .isInstanceOfSatisfying(InternalException.class, code("SERVICE_UNAVAILABLE"));
        assertThat(this.rgw.users).containsKey(UID);
    }

    @Test
    @DisplayName("infrastructure sans métadonnées : 400 nommé à la création, la suppression aboutit sans rien appeler")
    void anInfrastructureWithoutStorage() {
        this.infrastructure.setMetadata(null);

        assertThatThrownBy(this::create).isInstanceOfSatisfying(InternalException.class,
                code("INFRASTRUCTURE_CONFIGURATION_ERROR", ManagedBucketStorage.ACCESS_SECRET));
        this.adapter.deleteManagedBucket(this.tenant, bucket()).block();
        assertThat(this.rgw.calls).isEmpty();
    }
}
