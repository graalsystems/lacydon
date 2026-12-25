package graal.systems.tenant.domain;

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

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import graal.systems.core.ConflictException;
import graal.systems.core.Metadata;
import graal.systems.core.SharedConstants;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.Tenant;
import graal.systems.core.TenantIdentifiers;
import graal.systems.core.date.InstantFactory;
import graal.systems.jdbc.cluster.ReplicaBus;
import graal.systems.tenant.StandardErrorCodes;
import graal.systems.tenant.adapter.TenantIdentityAdapter;
import graal.systems.tenant.adapter.TenantPlatformAdapter;
import graal.systems.tenant.adapter.TenantDataPurgeAdapter;
import graal.systems.tenant.adapter.TenantRegistryAdapter;
import graal.systems.tenant.port.TenantManagerInputPort;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.cache.CacheMono;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Signal;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class TenantManager implements TenantManagerInputPort {

    /** The only value the legacy ever set on a created tenant (the other, `admin`, is the platform tenant's). */
    static final String DEFAULT_TENANT_TYPE = "internal";

    /** Default tier. The only `sku` present in the seed of the `graal` context (s_system.quota). */
    static final String DEFAULT_TENANT_SKU = "basic";

    /**
     * Form of a tenant ID supplied by the caller: a slug, because it becomes an
     * {@code X-Tenant} header, a URL segment ({@code /tenants/{id}}, guarded by the security
     * chain on {@code [\\d|\\w|-]+}) and the prefix of two S3 buckets (lowercase, 3 to 63
     * characters, {@code <id>-libraries}). 2 to 50 characters to leave room for the suffix.
     */
    static final Pattern TENANT_ID = Pattern.compile("^[a-z0-9][a-z0-9-]{1,49}$");

    private final TenantRegistryAdapter tenantRegistryAdapter;
    private final TenantIdentityAdapter tenantIdentityAdapter;
    private final List<TenantPlatformAdapter> tenantPlatformAdapters;
    /**
     * Optional (`ObjectProvider`): without an implementation, deletion behaves as before.
     * See {@link graal.systems.tenant.adapter.TenantDataPurgeAdapter} — a deleted tenant
     * left its users behind, and a tenant recreated under the SAME ID inherited
     * them: accounts whose realm no longer exists, and a login that fails for no visible
     * reason.
     */
    private final ObjectProvider<TenantDataPurgeAdapter> tenantDataPurge;
    private final InstantFactory instantFactory;

    /**
     * Tenant resolution cache. It is on the path of EVERY authenticated request: the
     * security chain resolves the tenant to know which realm validates the token.
     *
     * <p><strong>Local to the process</strong> — but its invalidation no longer is (audit R3.6). Before, an
     * update or a deletion only invalidated the replica that executed it, and
     * {@code expireAfterAccess(60 min)} on a cache read at EVERY request never expired
     * an active tenant: on another replica, a deleted tenant stayed resolved
     * indefinitely. Now:</p>
     * <ul>
     *   <li>the invalidation is BROADCAST to all replicas ({@link #CACHE_CHANNEL},
     *       {@link ReplicaBus}); when an interrupted listening resumes ({@link ReplicaBus#RESYNC}),
     *       the replica empties its whole cache;</li>
     *   <li>safety net if a message gets lost anyway: {@code expireAfterWrite(5 min)}, a hard bound
     *       on how long a replica can serve a stale tenant.</li>
     * </ul>
     */
    private Cache<String, Tenant> cache = CacheBuilder.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(5))
            .build();

    /** The tenant cache invalidation channel: payload = the tenant's ID. */
    public static final String CACHE_CHANNEL = "graal_tenant_cache";

    private ReplicaBus replicaBus;

    /**
     * Optional for unit tests; always present in the application
     * ({@code ReplicaClusterConfiguration}). We subscribe here: it is the only point where the bus arrives.
     */
    @Autowired(required = false)
    void setReplicaBus(ReplicaBus replicaBus) {
        this.replicaBus = replicaBus;
        replicaBus.listen(CACHE_CHANNEL)
                .retryWhen(reactor.util.retry.Retry.backoff(Long.MAX_VALUE, Duration.ofSeconds(1)).maxBackoff(Duration.ofSeconds(30)))
                .subscribe(id -> {
                    if (ReplicaBus.RESYNC.equals(id)) {
                        this.cache.invalidateAll();
                    } else {
                        this.cache.invalidate(id);
                    }
                });
    }

    /** Invalidates the tenant here, then on all replicas. */
    private Mono<Void> invalidate(String tenantId) {
        this.cache.invalidate(tenantId);
        if (this.replicaBus == null) {
            return Mono.empty();
        }
        return this.replicaBus.publish(CACHE_CHANNEL, tenantId)
                .onErrorResume(e -> {
                    log.warn("Invalidation of tenant {} not broadcast to the other replicas ({}): stale for 5 min at most",
                            tenantId, e.getMessage());
                    return Mono.empty();
                });
    }

    @Value("${s3.admin.type}")
    private String s3AdminType;

    /**
     * For a development installation that deletes and recreates the same organization (dev/seed).
     * False: an identifier is given once.
     */
    @Value("${graal.tenants.reuse-deleted-ids:false}")
    private boolean reuseDeletedIds;

    @PostConstruct
    void warnWhenIdentifiersAreReused() {
        if (this.reuseDeletedIds) {
            log.warn("graal.tenants.reuse-deleted-ids is true: an organization created under the identifier of a deleted"
                    + " one gets back what that deletion kept or could not remove (usage, invoices, a bucket) and, if"
                    + " version 0.2.2 or earlier deleted it, its model keys, devices and tokens. For development"
                    + " installations only.");
        }
    }

    @Override
    public Flux<Tenant> findTenants() {
        return this.tenantRegistryAdapter.findTenants();
    }

    @Override
    public Mono<Tenant> findTenantByTenantId(String id) {
        return CacheMono
                .lookup(key -> Mono.justOrEmpty(this.cache.getIfPresent(id))
                        .map(Signal::next), id)
                .onCacheMissResume(this.tenantRegistryAdapter.findTenantById(id))
                .andWriteWith((key, signal) -> Mono.fromRunnable(() ->
                        Optional.ofNullable(signal.get())
                                .ifPresent(value -> this.cache.put(id, value))));
    }

    private TenantPlatformAdapter getAdapter(String type) {
        TenantPlatformAdapter tenantPlatformAdapter = this.tenantPlatformAdapters.stream()
                .filter(e -> e.isSupported(type))
                .findFirst()
                .orElseThrow(() -> StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException());
        return tenantPlatformAdapter;
    }

    /**
     * First create the tenant on remote IDP then in registry
     *
     * @param tenant
     * @return
     */
    @Override
    public Mono<Tenant> createTenant(Tenant tenant) {
        // The three steps of the old `TODO 0/ 1/ 4/` are done, in this order, by provision(): the realm
        // (idp), then the row (registry), then the storage resources — each one undone if a later one
        // fails. Order kept by TenantManagerTest#provisionGoesIdpThenRegistryThenResources (2026-10-06).
        // ┌─ THE TWO NOT NULL COLUMNS THAT NOBODY CAN MAKE UP ─────────────────────────────────┐
        // │ s_tenant.tenant has SEVEN NOT NULL columns: id, type, name, sku, email, created,   │
        // │ updated. `type` and `sku` got a default at S3 (J2 §4bis no.4); `created` and       │
        // │ `updated` come from the clock. `name` and `email` remain, which only the caller    │
        // │ knows — and which the REST contract does not declare mandatory.                    │
        // │                                                                                    │
        // │ Measured on 2026-09-25, POST /tenants without `email`:                             │
        // │   [23502] null value in column "email" of relation "tenant" violates not-null …    │
        // │   -> 500, AFTER the Keycloak realm was created. The compensation did delete it     │
        // │   (verified: 0 orphaned realm), but the caller got "500 Server Error" for          │
        // │   a missing field. We refuse at the entry, NAMING the field (ADR 0014:             │
        // │   MISSING_PARAMETER fills `errors[].field`), before touching Keycloak.             │
        // └────────────────────────────────────────────────────────────────────────────────────┘
        if (StringUtils.isBlank(tenant.getName())) {
            return Mono.error(SharedErrorCodes.MISSING_PARAMETER.wrapAsException("name"));
        }
        if (StringUtils.isBlank(tenant.getEmail())) {
            return Mono.error(SharedErrorCodes.MISSING_PARAMETER.wrapAsException("email"));
        }
        Instant now = this.instantFactory.now();
        tenant.setUpdated(now);
        tenant.setCreated(now);
        tenant.setRealm(RealmUtils.generateRealmName(tenant) + "-" + UUID.randomUUID());
        if (tenant.getMetadata() == null) {
            tenant.setMetadata(new Metadata());
        }
        // `type` is NOT NULL in the database (changelog init-tenant-1-table) and the REST contract does not
        // require it: a caller omitting it made the insert fail AFTER the Keycloak
        // realm was created. Measured on 2026-09-25:
        //   ERROR: null value in column "type" of relation "tenant" violates not-null constraint
        // The legacy only ever used two values (noted in its seed CSVs): `admin`
        // for the platform tenant, `internal` for all the others. No code reads this
        // field; so we take `internal` as default rather than inventing a vocabulary.
        if (StringUtils.isBlank(tenant.getType())) {
            tenant.setType(DEFAULT_TENANT_TYPE);
        }
        // Same cause, same NOT NULL column. `sku`, on the other hand, IS read: quotas are selected by
        // `scope = 'default' or (scope = 'sku' and sku = :sku)`
        // (R2dbcQuotaRepositoryAdapterImpl). The seed of the `graal` context sets 24 `default` quotas
        // and a single per-sku quota, that of `basic` — noted in the database on 2026-09-25. So we take
        // `basic`: the tenant receives the 24 common quotas PLUS that of this tier, which is
        // exactly what the only existing reference data describes. The day billing
        // comes back, it is here that the tier is decided, not in the database.
        if (StringUtils.isBlank(tenant.getSku())) {
            tenant.setSku(DEFAULT_TENANT_SKU);
        }
        // ┌─ THE CALLER'S ID IS HONORED ───────────────────────────────────────────────────────┐
        // │ The legacy always overwrote the id with a UUID: the demo (docs/strategy/scenario- │
        // │ demo-v0.md) wants `X-Tenant: energie-demo`, not a UUID, and dev/smoke A5 already   │
        // │ sent an id that nobody read. Measured on 2026-09-25: POST /tenants                 │
        // │ {"id":"energie-demo"} → 201 with id=790b1838-…. A supplied, well-formed id is      │
        // │ kept; otherwise UUID, as before. And since a supplied id MAY already exist, we     │
        // │ check it BEFORE creating anything: the failure compensation deletes the            │
        // │ row by id, it would have erased the existing tenant instead of the duplicate.      │
        // └────────────────────────────────────────────────────────────────────────────────────┘
        if (StringUtils.isBlank(tenant.getId())) {
            tenant.setId(UUID.randomUUID().toString());
        } else if (!TENANT_ID.matcher(tenant.getId()).matches()) {
            return Mono.error(StandardErrorCodes.ILLEGAL_OPERATION.wrapAsException(
                    "Tenant id must match " + TENANT_ID.pattern() + " (got '" + tenant.getId() + "')"));
        }
        return this.tenantRegistryAdapter.findTenantById(tenant.getId())
                .flatMap(existing -> Mono.<Tenant>error(StandardErrorCodes.ILLEGAL_OPERATION.wrapAsException(
                        "Tenant " + tenant.getId() + " already exists")))
                .switchIfEmpty(Mono.defer(() -> identifierNeverGiven(tenant.getId())
                        .then(Mono.defer(() -> provision(tenant)))));
    }

    /**
     * Two identifiers are the same when {@link TenantIdentifiers#lakeSchema} gives them the same lake schema ({@code Acme-1},
     * {@code acme_1}): that is coarser than the names of the buckets. {@link #TENANT_ID} admits no two such
     * identifiers, but a row written before it, or by hand, may hold one.
     */
    private Mono<Void> identifierNeverGiven(String id) {
        String form = TenantIdentifiers.lakeSchema(id);
        Mono<Void> living = this.tenantRegistryAdapter.findTenantIds()
                .filter(other -> TenantIdentifiers.lakeSchema(other).equals(form))
                .next()
                .flatMap(other -> Mono.error(taken(id, "it names the same data as organization '" + other + "'")));
        Mono<Void> former = this.reuseDeletedIds ? Mono.empty() : this.tenantRegistryAdapter.findFormerTenants()
                .filter(other -> TenantIdentifiers.lakeSchema(other.id()).equals(form))
                .next()
                .flatMap(other -> Mono.error(taken(id, "organization '" + other.id() + "' was deleted on "
                        + LocalDate.ofInstant(other.deleted(), ZoneOffset.UTC) + ", and an identifier is given once")));
        return living.then(former);
    }

    private static ConflictException taken(String id, String why) {
        return new ConflictException(StandardErrorCodes.TENANT_ID_ALREADY_USED.getError(id, why));
    }

    private Mono<Tenant> provision(Tenant tenant) {
        return this.tenantIdentityAdapter.createTenant(tenant)
                .onErrorStop()
                .flatMap(t -> this.tenantRegistryAdapter.createTenant(t))
                .flatMap(t -> {
                    TenantPlatformAdapter adapter = this.getAdapter(this.s3AdminType);
                    return adapter.createTenantResources(t)
                            .flatMap(s -> adapter.enrichMetadata(s));
                })
//                .flatMap(t -> Boolean.valueOf(t.getMetadata().any().get("create-resources").toString()) ? this.tenantPlatformAdapter.createTenantResources(t) : Mono.just(t))
//                .flatMap(t -> Boolean.valueOf(t.getMetadata().any().get("create-resources").toString()) ? this.tenantPlatformAdapter.enrichMetadata(t) : Mono.just(t))
                .flatMap(t -> this.tenantRegistryAdapter.updateTenant(t))
                // ┌─ THE COMPENSATION COMPENSATED NOTHING ───────────────────────────────────────┐
                // │ `onErrorContinue` called `deleteTenant(tenant)` and threw away the Mono.     │
                // │ A Mono that is not subscribed executes NOTHING: the Keycloak realm stayed    │
                // │ in place while the database row did not exist. Observed on 2026-09-25 after  │
                // │ the failure on `type` — the realm was there, the tenant nowhere.             │
                // │                                                                              │
                // │ `onErrorResume` subscribes the deletion, then RE-PROPAGATES the error: the   │
                // │ caller still sees their failure, and both sides stay in agreement. If the    │
                // │ deletion fails in turn, we log it and still return the                       │
                // │ original error, which is the cause.                                          │
                // └──────────────────────────────────────────────────────────────────────────────┘
                .onErrorResume(error -> {
                    log.error("Creation of tenant {} failed, rolling back (realm {} + database row)",
                            tenant.getId(), tenant.getRealm(), error);
                    // TWO things to undo, not one. Creation first writes the realm, THEN the
                    // database row, THEN the S3 resources; a failure at the third step left
                    // the row behind. Observed on 2026-09-25: a tenant in the database whose
                    // realm no longer existed. Both deletions ignore the absence of their target
                    // (the failure may have occurred before one or the other).
                    return this.tenantIdentityAdapter.deleteTenant(tenant)
                            .onErrorResume(cleanup -> {
                                log.error("Realm {} could not be deleted: it remains orphaned",
                                        tenant.getRealm(), cleanup);
                                return Mono.empty();
                            })
                            .then(this.tenantRegistryAdapter.deleteTenantById(tenant.getId())
                                    .onErrorResume(cleanup -> {
                                        log.error("The row of tenant {} could not be deleted: it remains orphaned",
                                                tenant.getId(), cleanup);
                                        return Mono.empty();
                                    }))
                            .then(Mono.error(error));
                });
        //TODO create event-update identity
    }

    /**
     * The storage of a tenant created without it (adapter absent or failing at the time, or buckets
     * deleted since): {@code createTenantResources} on the tenant as it is in the database, then
     * sealed rewrite (the registry seals the keys named like secrets) and cache
     * invalidation. The adapters are idempotent: a bucket already owned by the tenant is kept, keys that
     * work are not rewritten (a run in progress holds them), a bucket of another owner
     * is refused and named. The permission (platform administrator) is checked by the API.
     */
    @Override
    public Mono<Tenant> reprovisionStorage(String tenantId) {
        return this.tenantRegistryAdapter.findTenantById(tenantId)
                .flatMap(t -> {
                    TenantPlatformAdapter adapter = this.getAdapter(this.s3AdminType);
                    return adapter.createTenantResources(t).flatMap(adapter::enrichMetadata);
                })
                .flatMap(t -> {
                    t.setUpdated(this.instantFactory.now());
                    return this.tenantRegistryAdapter.updateTenant(t);
                })
                .flatMap(t -> invalidate(tenantId).thenReturn(t));
    }

    @Override
    public Mono<Tenant> updateTenant(Tenant oldTenant, Tenant newTenant) {
        Instant now = this.instantFactory.now();
        newTenant.setUpdated(now);
        return this.tenantRegistryAdapter.updateTenant(newTenant)
                .flatMap(t -> invalidate(newTenant.getId()).thenReturn(t));
    }

    @Override
    public Mono<Tenant> deleteTenantByTenantId(String tenantId) {
        if (SharedConstants.ADMIN_TENANT.equals(tenantId)) {
            return Mono.error(StandardErrorCodes.ILLEGAL_OPERATION.wrapAsException("Can delete admin tenant"));
        }
        return this.findTenantByTenantId(tenantId)
                // ┌─ THE ORDER OF DELETION, AND WHY IT MATTERS ─────────────────────────────────┐
                // │ Before: realm THEN S3 resources THEN database row, without compensation.    │
                // │ The S3 resources failed (501 from the vault, before ADR 0015), so the chain │
                // │ stopped AFTER deleting the realm and BEFORE deleting the row:               │
                // │ a tenant in the database whose realm no longer exists — unusable, and no    │
                // │ longer deletable since every new attempt replayed the same failure.         │
                // │ Observed by workstream 14 (docs/handoff/J3-14.md) on `energie-demo`.        │
                // │                                                                             │
                // │ Now: the S3 resources first, and BEST-EFFORT — a bucket that                │
                // │ survives is recoverable and visible, whereas a half-deleted tenant          │
                // │ is not. Then the realm, then the row. If the row fails after the            │
                // │ realm has been deleted, we say so as ERROR with both IDs: it is             │
                // │ the only state that can no longer be undone (a realm cannot be recreated    │
                // │ identically, its clients and their secrets are lost).                       │
                // └─────────────────────────────────────────────────────────────────────────────┘
                .flatMap(t -> deleteResources(t)
                        .onErrorResume(error -> {
                            log.warn("The S3 resources of tenant {} could not be deleted;"
                                    + " the deletion continues, the buckets remain to be cleaned up by hand",
                                    t.getId(), error);
                            return Mono.empty();
                        })
                        // The rows of the OTHER modules first: as long as the tenant's row
                        // exists, they are still reachable and attachable. Afterwards, they are
                        // orphaned and nobody knows any more whom they belonged to.
                        .then(Mono.defer(() -> {
                            TenantDataPurgeAdapter purge = this.tenantDataPurge.getIfAvailable();
                            return purge == null ? Mono.<Void>empty() : purge.purge(t);
                        }))
                        .then(this.tenantIdentityAdapter.deleteTenant(t))
                        .then(Mono.defer(() -> this.tenantRegistryAdapter.retireTenantById(t.getId(), this.instantFactory.now()))
                                .onErrorResume(error -> {
                                    log.error("INCONSISTENCY: realm {} of tenant {} is deleted but its row"
                                            + " s_tenant.tenant could not be. The tenant is unusable:"
                                            + " delete the row by hand.", t.getRealm(), t.getId(), error);
                                    return Mono.error(error);
                                }))
                        // ┌─ THE DELETED TENANT STAYED RESOLVED FOR ONE HOUR ─────────────────────┐
                        // │ `updateTenant` invalidated the cache, deletion did NOT. Measured on   │
                        // │ 2026-09-25 (dev/smoke A9, workstream 11): DELETE /tenants/{id} → 202, │
                        // │ then GET /tenants/{id}?attribute=realm → 200 with the realm of a      │
                        // │ realm that no longer exists. It is not just a red smoke test: this    │
                        // │ cache is the one the SECURITY CHAIN queries at every request, so      │
                        // │ the deleted tenant's tokens kept being accepted (since its Keycloak   │
                        // │ realm was deleted, validation then failed — but by accident, not      │
                        // │ by decision).                                                         │
                        // └───────────────────────────────────────────────────────────────────────┘
                        .then(Mono.defer(() -> invalidate(t.getId())))
                        .thenReturn(t))
                .doOnError(error -> log.error("Deletion of tenant {} failed, a second deletion resumes it", tenantId, error))
                // A caller that hangs up (or a gateway that times out) cancels its subscription: `cache` never
                // cancels its source, so the deletion goes to its end instead of stopping in the middle.
                .cache();
    }

    private Mono<Void> deleteResources(Tenant tenant) {
        TenantPlatformAdapter adapter = this.getAdapter(this.s3AdminType);
        return adapter.deleteTenantResources(tenant)
                .then();
    }
}
