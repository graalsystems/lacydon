package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.LowCodeCredentials;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.adapter.SecretRepositoryAdapter;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.core.Quotas;
import graal.systems.core.Secret;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A tenant's secrets, sealed by the {@link TenantSecretStore} port
 * (<a href="../../../../../../../../../../docs/adr/0015-tenant-secrets-are-encrypted-in-the-database.md">ADR 0015</a>).
 *
 * <h2>What changed on 2026-09-26</h2>
 * <p>This manager wrote to and read from <strong>HashiCorp Vault</strong>, through
 * {@code VaultRepositoryAdapterFactory}. Vault was removed along with the old platform: the
 * factory therefore returned <strong>501 {@code feature_disabled / tenant-secret-store}</strong> for
 * every tenant, and with it <strong>the whole secrets feature</strong> — {@code POST /secrets},
 * but also {@code POST /buckets}, which starts by creating two secrets (the bucket's S3
 * credentials). Measurement of 2026-09-26, "bucket" step of the demonstration seed:
 * {@code 501 feature_disabled: The feature 'tenant-secret-store' is not enabled on this installation}.</p>
 *
 * <p>The port already existed and its default value is encryption in the database (AES-256-GCM, key
 * per tenant derived from {@code GRAAL_SECRETS_SALT_KEY} by HKDF). It only needed to be used:
 * the {@code s_system.secret.data} column now carries the sealed form {@code enc:v1:…} instead
 * of the clear text, and {@code open} returns as is a value it does not recognize — so the
 * rows written <strong>before</strong> this change can still be read. A tenant whose
 * metadata designates a Vault keeps going through Vault
 * ({@code RoutingTenantSecretStore}).</p>
 *
 * <p>The clear text only crosses two borders: the caller who creates the secret, and the caller who
 * reads it with the {@code /secret/read} permission. Nothing is logged.</p>
 *
 * <h2>The tenant's external vault (ADR 0095, 2026-10-27)</h2>
 * <p>The value goes through {@link TenantSecretValues}: into the tenant's external vault if it has designated
 * one
 * (the column only keeps the reference {@code ext:v1:…}), sealed in the database otherwise. Every write or read
 * of the
 * external vault happens AFTER the permission check, never before.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class SecretManager implements SecretManagerInputPort {

    private final SecretRepositoryAdapter secretRepositoryAdapter;
    private final InstantFactory instantFactory;
    private final TenantSecretValues values;
    private final SearchOperationAdapter searchOperationAdapter;
    private final QuotaManagerInputPort quotaManagerInputPort;
    private final RbacService rbacService;
    private final graal.systems.system.adapter.BucketRepositoryAdapter bucketRepositoryAdapter;

    @Override
    public Flux<Secret> findSecrets(Tenant tenant) {
        return this.secretRepositoryAdapter.findSecrets(tenant)
                .filterWhen(i -> this.rbacService.hasPermission(tenant, i, CommonActions.SECRET_READ));
    }

    @Override
    public Mono<Secret> findSecretById(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.SECRET, id, CommonActions.SECRET_READ,
                this.secretRepositoryAdapter.findSecretById(tenant, id)
                        .flatMap(secret -> refuseHeld(secret).then(Mono.defer(() -> open(tenant, secret)))));
    }

    @Override
    public Mono<Secret> findSecretMetadataById(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.SECRET, id, CommonActions.SECRET_READ,
                this.secretRepositoryAdapter.findSecretById(tenant, id));
    }

    @Override
    public Mono<Secret> updateSecret(Tenant tenant, Secret oldSecret, Secret newSecret) {
        // Security review of 2026-10-02: the permissions were checked on oldSecret, but the write
        // targeted newSecret.getId(), coming from the patch — `replace /id` rewrote ANOTHER secret, labels
        // included. The id (and the creation) stay those of the checked secret, and the labels that DESIGNATE
        // a secret (its bucket, its project) are not changed by a PATCH.
        keepImmutable(oldSecret, newSecret);
        // The clear value does not survive the call: we seal BEFORE writing. An already sealed
        // value (read then rewrite of the same object) is not sealed twice. ADR 0095: sealing
        // may WRITE to the external vault, so it happens AFTER the permission check.
        String clearText = newSecret.getData();
        String previous = oldSecret.getData();
        return this.rbacService.doIfPermission(tenant, CommonActions.SECRET, oldSecret.getId(), CommonActions.SECRET_EDIT,
                refuseHeld(oldSecret)
                        .then(refuseManagedValueChange(tenant, oldSecret, clearText))
                        .then(Mono.defer(() -> seal(tenant, newSecret).map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())))
                        .flatMap(sealed -> {
                            newSecret.setData(sealed.orElse(null));
                            return this.secretRepositoryAdapter.updateSecret(tenant, newSecret)
                                    .flatMap(j -> forgetReplaced(tenant, previous, sealed.orElse(null)).thenReturn(j));
                        })
                        .flatMap(j -> this.searchOperationAdapter.update(tenant, j).thenReturn(j))
                        .map(j -> {
                            j.setData(clearText);
                            return j;
                        })
        );
    }

    @Override
    public Flux<Secret> findSecretsByIds(Tenant tenant, List<String> ids) {
        // ADR 0095: the permission first, the value next (opening it may call the external vault).
        return this.secretRepositoryAdapter.findSecretsByIds(tenant, ids)
                .filterWhen(i -> this.rbacService.hasPermission(tenant, i, CommonActions.SECRET_READ))
                .concatMap(secret -> refuseHeld(secret).then(Mono.defer(() -> open(tenant, secret))));
    }

    @Override
    public Mono<Secret> createSecret(Tenant tenant, Secret secret) {
        // Security review of 2026-10-02 (6): attaching a secret to a project makes it deliverable to the
        // low-code runs of THAT project; as for a bucket, one must be able to modify that project. And its
        // destination (lowcode-host) has a canonical form (3, 16): the comparison is exact.
        if (secret.getLabels() != null && secret.getLabels().containsKey(LowCodeCredentials.SECRET_HOST_LABEL)
                && !LowCodeCredentials.isCanonicalHost(secret.getLabels().get(LowCodeCredentials.SECRET_HOST_LABEL))) {
            return Mono.error(graal.systems.core.SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                    "labels." + LowCodeCredentials.SECRET_HOST_LABEL, "<fqdn or ip>:<port>, lowercase, port without leading zero",
                    secret.getLabels().get(LowCodeCredentials.SECRET_HOST_LABEL)));
        }
        if (secret.getLabels() != null && secret.getLabels().containsKey(LowCodeCredentials.SECRET_API_HOST_LABEL)
                && !LowCodeCredentials.isCanonicalHost(secret.getLabels().get(LowCodeCredentials.SECRET_API_HOST_LABEL))) {
            return Mono.error(graal.systems.core.SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                    "labels." + LowCodeCredentials.SECRET_API_HOST_LABEL, "<fqdn or ip>:<port>, lowercase, port without leading zero",
                    secret.getLabels().get(LowCodeCredentials.SECRET_API_HOST_LABEL)));
        }
        String project = secret.getLabels() == null ? null : secret.getLabels().get(LowCodeCredentials.PROJECT_LABEL);
        Mono<Secret> created = Mono.defer(() -> internalCreateSecret(tenant, secret));
        if (graal.systems.system.HeldSecrets.isHeld(secret)) {
            // Only the platform sets this label (ADR 0114): by hand, it would make a secret that nobody reads or removes.
            created = ReactiveSecurityContextHolder.getContext()
                    .map(c -> SystemAuthentications.isSystem(c.getAuthentication()))
                    .defaultIfEmpty(false)
                    .flatMap(system -> system ? internalCreateSecret(tenant, secret)
                            : Mono.error(StandardErrorCodes.SECRET_HELD.wrapAsException("(new)", "labels reserved to the platform " + graal.systems.system.HeldSecrets.LABELS)));
        }
        return project == null ? created
                : this.rbacService.doIfPermission(tenant, CommonActions.PROJECT, project, CommonActions.PROJECT_EDIT, created);
    }

    private Mono<Secret> internalCreateSecret(Tenant tenant, Secret secret) {
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.SECRET_CREATE,
                this.quotaManagerInputPort.canUpdateQuota(tenant, Quotas.SECRETS_MAX, 1)
                        .flatMap(b -> {
                            if (b.getT1()) {
                                Instant now = this.instantFactory.now();
                                secret.setUpdated(now);
                                secret.setCreated(now);
                                secret.setId(UUID.randomUUID().toString());

                                // The clear text is returned to the caller (BucketManager needs it to
                                // sign its S3 requests) and does NOT go into the database.
                                String clearText = secret.getData();
                                return seal(tenant, secret).map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())
                                        .flatMap(sealed -> {
                                            secret.setData(sealed.orElse(null));
                                            // A value already written to the external vault must not stay there orphaned.
                                            return this.secretRepositoryAdapter.createSecret(tenant, secret)
                                                    .onErrorResume(e -> forgetQuietly(tenant, sealed.orElse(null)).then(Mono.error(e)));
                                        })
                                        .onErrorStop()
                                        .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p))
                                        .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.SECRETS_MAX, 1).thenReturn(p))
                                        .map(p -> {
                                            p.setData(clearText);
                                            return p;
                                        });
                            }
                            return Mono.error(StandardErrorCodes.QUOTA_EXCEEDED.wrapAsException("secrets", b.getT2(), b.getT3(), b.getT4()));
                        }));
    }

    @Override
    public Mono<Secret> deleteSecretById(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.SECRET, id, CommonActions.SECRET_DELETE,
                this.secretRepositoryAdapter.findSecretById(tenant, id)
                        .flatMap(s -> refuseHeld(s).thenReturn(s))
                        .flatMap(s -> this.secretRepositoryAdapter.deleteSecret(tenant, s).thenReturn(s))
                        .flatMap(s -> {
                                    // No effect when the sealed value lives in the database; deletes the value from the
                                    // tenant's external vault (ADR 0095), without making the deletion fail.
                                    return forgetQuietly(tenant, s.getData())
                                            .thenReturn(s)
                                            .then(this.searchOperationAdapter.delete(tenant, s))
                                            .then(this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.SECRETS_MAX, -1))
                                            .thenReturn(s);
                                }
                        ));
    }

    /**
     * The sealing key of a secret. It must be <strong>stable</strong> and
     * <strong>specific to the secret</strong>: the encrypted store binds it to the sealed value (additional
     * authenticated data), so a value does not decrypt under another key. The id
     * fits — the name does not: it can be changed by {@code PATCH}.
     */
    /** Labels set at creation, which attach a secret to what it protects: never changed by a PATCH. */
    static final java.util.Set<String> IMMUTABLE_LABELS = java.util.Set.of(
            LowCodeCredentials.SECRET_BUCKET_LABEL, LowCodeCredentials.PROJECT_LABEL, "project", LowCodeCredentials.SECRET_HOST_LABEL,
            LowCodeCredentials.SECRET_API_HOST_LABEL, graal.systems.system.HeldSecrets.KDC_ROOT_LABEL,
            graal.systems.system.HeldSecrets.DATAWAREHOUSE_MIGRATION_LABEL,
            // ADR 0114, lot K2 (PR 3): the password of a Kerberos identity and the realm of an identity key do not
            // change nature under it (read back at launch by LowCodeSecrets#kerberosSecret).
            LowCodeCredentials.SECRET_PASSWORD_LABEL, LowCodeCredentials.SECRET_REALM_LABEL,
            // Security review of K2/K4 (2026-11-25, minor 6): the keytab too. Removed by PATCH, the label turned a keytab
            // into an ordinary secret, handed over as LOWCODE_SECRET_* (LowCodeSecrets#secret only refuses a Kerberos key
            // through it).
            LowCodeCredentials.SECRET_KEYTAB_LABEL);

    static void keepImmutable(Secret oldSecret, Secret newSecret) {
        newSecret.setId(oldSecret.getId());
        newSecret.setCreated(oldSecret.getCreated());
        java.util.Map<String, String> labels = new java.util.HashMap<>(newSecret.getLabels() == null ? java.util.Map.of() : newSecret.getLabels());
        labels.keySet().removeAll(IMMUTABLE_LABELS);
        if (oldSecret.getLabels() != null) {
            oldSecret.getLabels().forEach((k, v) -> {
                if (IMMUTABLE_LABELS.contains(k)) {
                    labels.put(k, v);
                }
            });
        }
        newSecret.setLabels(labels);
    }

    /**
     * The keys of a MANAGED bucket are generated by the platform and set on the S3 user it creates:
     * replacing their value here would make the secret drift from the real user, silently. Explicit refusal
     * (2026-10-05). The secrets of an EXTERNAL bucket (S3, GCP: the user's credentials) can be replaced.
     */
    private Mono<Void> refuseManagedValueChange(Tenant tenant, Secret oldSecret, String newValue) {
        String bucketId = oldSecret.getLabels() == null ? null : oldSecret.getLabels().get("bucket");
        if (newValue == null || bucketId == null) {
            return Mono.empty();
        }
        return this.bucketRepositoryAdapter.findBucketByBucketId(tenant, bucketId)
                .filter(bucket -> bucket.getUri() instanceof graal.systems.system.ManagedS3Uri)
                .flatMap(bucket -> Mono.<Void>error(StandardErrorCodes.SECRET_MANAGED.wrapAsException(
                        oldSecret.getId(), "keys of managed bucket " + bucketId)));
    }

    /** A secret held by the platform is neither opened, replaced nor removed through the ordinary paths. */
    private static Mono<Void> refuseHeld(Secret secret) {
        return graal.systems.system.HeldSecrets.isHeld(secret)
                ? Mono.error(StandardErrorCodes.SECRET_HELD.wrapAsException(secret.getId(), graal.systems.system.HeldSecrets.holder(secret)))
                : Mono.empty();
    }

    @Override
    public Mono<Secret> internalOpenHeldSecret(Tenant tenant, String id) {
        return this.secretRepositoryAdapter.findSecretById(tenant, id)
                .filter(graal.systems.system.HeldSecrets::isHeld)
                .flatMap(secret -> open(tenant, secret));
    }

    @Override
    public Mono<Secret> internalDeleteHeldSecret(Tenant tenant, String id) {
        return this.secretRepositoryAdapter.findSecretById(tenant, id)
                .filter(graal.systems.system.HeldSecrets::isHeld)
                .flatMap(s -> this.secretRepositoryAdapter.deleteSecret(tenant, s).thenReturn(s))
                .flatMap(s -> forgetQuietly(tenant, s.getData())
                        .then(this.searchOperationAdapter.delete(tenant, s))
                        .then(this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.SECRETS_MAX, -1))
                        .thenReturn(s));
    }

    /** The stored form of the value (sealed in the database or external reference); empty if the secret carries none. */
    private Mono<String> seal(Tenant tenant, Secret secret) {
        String data = secret.getData();
        if (data == null) {
            return Mono.empty();
        }
        if (this.values.isSealed(data)) {
            return Mono.just(data);
        }
        return this.values.seal(tenant, secret.getId(), data);
    }

    private Mono<Secret> open(Tenant tenant, Secret secret) {
        return this.values.open(tenant, secret.getId(), secret.getData())
                .map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())
                .map(clear -> {
                    secret.setData(clear.orElse(null));
                    return secret;
                });
    }

    /** The old external value, replaced by another reference (or resealed in the database): it leaves the vault. */
    private Mono<Void> forgetReplaced(Tenant tenant, String previous, String next) {
        // next null: the PATCH keeps the old value (coalesce in the column) — above all, do not forget it
        if (next == null || !TenantSecretValues.isExternal(previous) || previous.equals(next)) {
            return Mono.empty();
        }
        return forgetQuietly(tenant, previous);
    }

    private Mono<Void> forgetQuietly(Tenant tenant, String stored) {
        return this.values.forget(tenant, stored)
                .onErrorResume(e -> {
                    log.warn("Tenant {}: a value could not be deleted from its external vault ({}); it remains there",
                            tenant.getId(), e instanceof graal.systems.core.InternalException ie && ie.getError() != null
                                    ? ie.getError().getCode() : e.getClass().getSimpleName());
                    return Mono.empty();
                });
    }
}
