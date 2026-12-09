package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.Infrastructure;
import graal.systems.system.ManagedBucketStorage;
import org.springframework.test.util.ReflectionTestUtils;
import org.twonote.rgwadmin4j.RgwAdmin;
import org.twonote.rgwadmin4j.impl.RgwAdminException;
import org.twonote.rgwadmin4j.model.S3Credential;
import org.twonote.rgwadmin4j.model.User;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.model.BucketAlreadyExistsException;
import software.amazon.awssdk.services.s3.model.BucketAlreadyOwnedByYouException;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.CreateBucketResponse;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Un RGW Ceph EN MÉMOIRE, à état : utilisateurs (uid → clés, {@code max-buckets}), buckets (nom → propriétaire), et un
 * client S3 qui n'accepte une requête que signée par une clé connue — c'est ce qui donne un sens à la preuve
 * {@code HeadBucket}. Ce n'est PAS le dialecte du RGW : la mesure qui compte reste un vrai RGW (non fait).
 */
public class FakeRgw implements CephManagedBucketInfrastructureAdapter.RgwConnections {

    public enum Mode {
        /** Se comporte comme un RGW. */
        NORMAL,
        /** L'administration rend 2xx et ne fait RIEN (la leçon SeaweedFS). */
        ADMIN_NOOP,
        /** Pas d'API {@code /admin} : 404, que le client rend en {@code null}. */
        ADMIN_ABSENT,
        /** Les clés d'administration n'ont pas les caps : 403 AccessDenied. */
        ADMIN_FORBIDDEN,
        /** L'administration est injoignable (IOException → RgwAdminException 500). */
        ADMIN_DOWN,
        /** L'administration répond, le S3 ne répond plus (après la création de l'utilisateur). */
        S3_DOWN,
        /** Tout passe, sauf la preuve : le HeadBucket signé est refusé (403). */
        HEAD_DENIED
    }

    public record Key(String access, String secret) {
    }

    public final Map<String, Key> users = new ConcurrentHashMap<>();
    public final Map<String, String> maxBuckets = new ConcurrentHashMap<>();
    /** nom du bucket → uid du propriétaire. */
    public final Map<String, String> buckets = new ConcurrentHashMap<>();
    public final List<String> calls = new CopyOnWriteArrayList<>();
    public final List<String> threads = new CopyOnWriteArrayList<>();
    public final List<String> adminEndpoints = new CopyOnWriteArrayList<>();
    public volatile Mode mode = Mode.NORMAL;

    @Override
    public RgwAdmin admin(ManagedBucketStorage storage) {
        this.adminEndpoints.add(storage.endpoint() + " as " + storage.accessId());
        return (RgwAdmin) Proxy.newProxyInstance(RgwAdmin.class.getClassLoader(), new Class<?>[]{RgwAdmin.class}, (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) {
                return method.invoke(this, args);
            }
            this.calls.add(method.getName() + (args == null ? "" : " " + args[0]));
            this.threads.add(Thread.currentThread().getName());
            switch (this.mode) {
                case ADMIN_DOWN -> throw new RgwAdminException(500, "IOException", new IOException("connect timed out"));
                case ADMIN_FORBIDDEN -> throw new RgwAdminException(403, "AccessDenied");
                default -> {
                }
            }
            return switch (method.getName()) {
                case "createUser" -> createUser((String) args[0], castMap(args[1]));
                case "getUserInfo" -> Optional.ofNullable(this.users.get((String) args[0])).map(k -> user((String) args[0], k));
                case "removeUser" -> {
                    String uid = (String) args[0];
                    this.users.remove(uid);
                    this.buckets.values().removeIf(uid::equals); // purge-data
                    yield null;
                }
                case "removeBucket" -> {
                    this.buckets.remove((String) args[0]);
                    yield null;
                }
                default -> throw new UnsupportedOperationException("FakeRgw: " + method.getName());
            };
        });
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> castMap(Object o) {
        return (Map<String, String>) o;
    }

    private User createUser(String uid, Map<String, String> params) {
        Key wanted = new Key(params.get("access-key"), params.get("secret-key"));
        if (this.mode == Mode.ADMIN_ABSENT) {
            return null;
        }
        if (this.mode == Mode.ADMIN_NOOP) {
            return user(uid, wanted);
        }
        if (this.users.containsKey(uid)) {
            throw new RgwAdminException(409, "UserAlreadyExists");
        }
        if (this.users.values().stream().anyMatch(k -> k.access().equals(wanted.access()))) {
            throw new RgwAdminException(409, "KeyExists");
        }
        this.users.put(uid, wanted);
        this.maxBuckets.put(uid, params.getOrDefault("max-buckets", "1000"));
        return user(uid, wanted);
    }

    static User user(String uid, Key key) {
        S3Credential credential = new S3Credential();
        ReflectionTestUtils.setField(credential, "userId", uid);
        ReflectionTestUtils.setField(credential, "accessKey", key.access());
        ReflectionTestUtils.setField(credential, "secretKey", key.secret());
        User user = new User();
        user.setUserId(uid);
        user.setS3Credentials(List.of(credential));
        return user;
    }

    @Override
    public S3AsyncClient s3(Infrastructure infrastructure, ManagedBucketStorage storage, String accessKey, String secretKey) {
        FakeRgw rgw = this;
        return new S3AsyncClient() {
            @Override
            public String serviceName() {
                return "s3";
            }

            @Override
            public void close() {
            }

            private String signer() {
                return rgw.users.entrySet().stream()
                        .filter(e -> e.getValue().equals(new Key(accessKey, secretKey)))
                        .map(Map.Entry::getKey).findFirst().orElse(null);
            }

            @Override
            public CompletableFuture<CreateBucketResponse> createBucket(CreateBucketRequest request) {
                rgw.calls.add("s3:createBucket " + request.bucket());
                rgw.threads.add(Thread.currentThread().getName());
                if (rgw.mode == Mode.S3_DOWN) {
                    return CompletableFuture.failedFuture(SdkClientException.create("Unable to execute HTTP request: connect timed out"));
                }
                String uid = signer();
                if (uid == null) {
                    return CompletableFuture.failedFuture(refused(403, "InvalidAccessKeyId"));
                }
                String owner = rgw.buckets.get(request.bucket());
                if (owner != null) {
                    return CompletableFuture.failedFuture(owner.equals(uid)
                            ? BucketAlreadyOwnedByYouException.builder().statusCode(409).build()
                            : BucketAlreadyExistsException.builder().statusCode(409).build());
                }
                long owned = rgw.buckets.values().stream().filter(uid::equals).count();
                if (owned >= Long.parseLong(rgw.maxBuckets.getOrDefault(uid, "1000"))) {
                    return CompletableFuture.failedFuture(refused(400, "TooManyBuckets"));
                }
                rgw.buckets.put(request.bucket(), uid);
                return CompletableFuture.completedFuture(CreateBucketResponse.builder().build());
            }

            @Override
            public CompletableFuture<HeadBucketResponse> headBucket(HeadBucketRequest request) {
                rgw.calls.add("s3:headBucket " + request.bucket());
                if (rgw.mode == Mode.S3_DOWN) {
                    return CompletableFuture.failedFuture(SdkClientException.create("Unable to execute HTTP request: connect timed out"));
                }
                if (rgw.mode == Mode.HEAD_DENIED) {
                    return CompletableFuture.failedFuture(refused(403, "AccessDenied"));
                }
                String uid = signer();
                if (uid == null) {
                    return CompletableFuture.failedFuture(refused(403, "InvalidAccessKeyId"));
                }
                String owner = rgw.buckets.get(request.bucket());
                if (owner == null) {
                    return CompletableFuture.failedFuture(refused(404, "NoSuchBucket"));
                }
                if (!owner.equals(uid)) {
                    return CompletableFuture.failedFuture(refused(403, "AccessDenied"));
                }
                return CompletableFuture.completedFuture(HeadBucketResponse.builder().build());
            }
        };
    }

    private static S3Exception refused(int status, String code) {
        return (S3Exception) S3Exception.builder().statusCode(status)
                .awsErrorDetails(AwsErrorDetails.builder().errorCode(code).build()).message(code).build();
    }
}
