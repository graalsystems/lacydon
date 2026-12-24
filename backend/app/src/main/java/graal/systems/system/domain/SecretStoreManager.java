package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalException;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.SecretStoreConnection;
import graal.systems.system.SecretStoreSettings;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.ExternalSecretStoreAdapter;
import graal.systems.system.adapter.SecretRepositoryAdapter;
import graal.systems.system.adapter.SecretStoreRepositoryAdapter;
import graal.systems.system.port.SecretStoreManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * The external vault of a tenant's secrets (ADR 0095): designate it, verify it, move the values into it and
 * bring them back. The permissions ({@code /tenant/admin} on the tenant) come BEFORE the body is read and before
 * any
 * call to the vault ({@code RightBeforeValidationTest}).
 */
@Slf4j
@Service
public class SecretStoreManager implements SecretStoreManagerInputPort {

    static final Set<String> CREDENTIALS = Set.of("client_secret", "token", "secret_id", "access_key_id", "secret_access_key");
    private static final Pattern KEY = Pattern.compile("[a-z][a-z0-9_]{0,63}");

    private final TenantSecretValues values;
    private final SecretStoreRepositoryAdapter repository;
    private final SecretRepositoryAdapter secrets;
    private final RbacService rbac;
    private final Set<String> allowed;
    private final boolean ambientIdentity;
    private Clock clock = Clock.systemUTC();

    public SecretStoreManager(TenantSecretValues values, SecretStoreRepositoryAdapter repository, SecretRepositoryAdapter secrets,
                              RbacService rbac,
                              @Value("${graal.secrets.external.providers:azure-key-vault,hashicorp-vault,aws-secrets-manager}") String providers,
                              @Value("${graal.secrets.external.ambient-identity:false}") boolean ambientIdentity) {
        this.values = values;
        this.repository = repository;
        this.secrets = secrets;
        this.rbac = rbac;
        this.allowed = new LinkedHashSet<>(Arrays.stream(providers == null ? new String[0] : providers.split(","))
                .map(String::strip).filter(s -> !s.isEmpty()).toList());
        this.ambientIdentity = ambientIdentity;
    }

    void clock(Clock clock) {
        this.clock = clock;
    }

    private <T> Mono<T> asTenantAdmin(Tenant tenant, Mono<T> work) {
        return this.rbac.doIfPermission(tenant, Scope.of(CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN), work);
    }

    // --- read -----------------------------------------------------------------------------------

    @Override
    public Mono<Map<String, Object>> find(Tenant tenant) {
        return asTenantAdmin(tenant, Mono.defer(() -> view(tenant)));
    }

    private Mono<Map<String, Object>> view(Tenant tenant) {
        return this.repository.findByTenant(tenant.getId()).map(Optional::of).defaultIfEmpty(Optional.empty())
                .zipWith(counts(tenant))
                .map(t -> {
                    Optional<SecretStoreSettings> settings = t.getT1();
                    Map<String, Object> view = new LinkedHashMap<>();
                    view.put("provider", settings.map(SecretStoreSettings::provider).orElse(SecretStoreSettings.DATABASE));
                    view.put("writes", settings.map(SecretStoreSettings::writes).orElse(SecretStoreSettings.DATABASE));
                    settings.ifPresent(s -> {
                        view.put("parameters", s.parameters());
                        view.put("credentials_set", new ArrayList<>(new TreeSet<>(this.values.openCredentials(tenant, s).keySet())));
                    });
                    view.put("values", t.getT2());
                    view.put("providers", List.copyOf(this.allowed));
                    view.put("ambient_identity", this.ambientIdentity);
                    settings.ifPresent(s -> {
                        view.put("created", s.created() == null ? null : s.created().toString());
                        view.put("updated", s.updated() == null ? null : s.updated().toString());
                    });
                    return view;
                });
    }

    private Mono<Map<String, Object>> counts(Tenant tenant) {
        return this.secrets.countData(tenant, TenantSecretValues.EXTERNAL_PREFIX)
                .map(c -> {
                    Map<String, Object> counts = new LinkedHashMap<>();
                    counts.put("database", c[1]);
                    counts.put("external", c[0]);
                    return counts;
                });
    }

    // --- designate, modify -----------------------------------------------------------------------

    @Override
    public Mono<Map<String, Object>> update(Tenant tenant, Mono<Map<String, Object>> body) {
        return asTenantAdmin(tenant, Mono.defer(() -> body.defaultIfEmpty(Map.of()).flatMap(b -> doUpdate(tenant, b))));
    }

    private Mono<Map<String, Object>> doUpdate(Tenant tenant, Map<String, Object> body) {
        String provider = text(body, "provider");
        if (provider == null) {
            return Mono.error(StandardErrorCodes.SECRET_STORE_INVALID.wrapAsException("provider is required (azure-key-vault, hashicorp-vault or aws-secrets-manager)"));
        }
        ExternalSecretStoreAdapter adapter;
        try {
            adapter = this.values.adapter(provider);
        } catch (FeatureDisabledException unknown) {
            return Mono.error(StandardErrorCodes.SECRET_STORE_INVALID.wrapAsException("unknown provider " + provider));
        }
        if (!this.allowed.contains(provider)) {
            return Mono.error(new FeatureDisabledException("secret-store/" + provider));
        }
        String writes = Optional.ofNullable(text(body, "writes")).orElse(SecretStoreSettings.EXTERNAL);
        if (!SecretStoreSettings.EXTERNAL.equals(writes) && !SecretStoreSettings.DATABASE.equals(writes)) {
            return Mono.error(StandardErrorCodes.SECRET_STORE_INVALID.wrapAsException("writes must be external or database"));
        }
        Map<String, String> parameters;
        Map<String, String> given;
        try {
            parameters = strings(body, "parameters", 2048);
            given = strings(body, "credentials", 8192);
        } catch (InternalException e) {
            return Mono.error(e);
        }
        for (String key : given.keySet()) {
            if (!CREDENTIALS.contains(key)) {
                return Mono.error(StandardErrorCodes.SECRET_STORE_INVALID.wrapAsException("unknown credential " + key + " (expected " + new TreeSet<>(CREDENTIALS) + ")"));
            }
        }
        for (String key : parameters.keySet()) {
            if (CREDENTIALS.contains(key)) {
                return Mono.error(StandardErrorCodes.SECRET_STORE_INVALID.wrapAsException(key + " is a credential: send it under credentials, never under parameters"));
            }
        }
        return this.repository.findByTenant(tenant.getId()).map(Optional::of).defaultIfEmpty(Optional.empty())
                .zipWith(this.secrets.countData(tenant, TenantSecretValues.EXTERNAL_PREFIX))
                .flatMap(t -> {
                    Optional<SecretStoreSettings> current = t.getT1();
                    long external = t.getT2()[0];
                    Map<String, String> credentials = new HashMap<>();
                    if (current.isPresent()) {
                        SecretStoreSettings c = current.get();
                        boolean sameStore = c.provider().equals(provider) && adapter.storeIdentity().stream()
                                .allMatch(k -> Objects.equals(blankToNull(c.parameters().get(k)), blankToNull(parameters.get(k))));
                        if (!sameStore && external > 0) {
                            return Mono.error(StandardErrorCodes.SECRET_STORE_IN_USE.conflict(external, c.provider()));
                        }
                        if (c.provider().equals(provider)) {
                            // a PUT that does not cite a credential keeps the previous one: rotation of a single one
                            credentials.putAll(this.values.openCredentials(tenant, c));
                        }
                    }
                    credentials.putAll(given);
                    SecretStoreConnection connection = new SecretStoreConnection(provider, tenant.getId(), parameters, credentials);
                    try {
                        adapter.validate(connection);
                    } catch (InternalException e) {
                        return Mono.error(e);
                    }
                    if (adapter.usesAmbientIdentity(connection) && !this.ambientIdentity) {
                        return Mono.error(new FeatureDisabledException("secret-store/ambient-identity"));
                    }
                    Instant now = this.clock.instant();
                    // verified BEFORE being saved: a vault that does not answer is never saved (502)
                    return this.values.bounded(adapter.check(connection), provider)
                            .then(Mono.defer(() -> this.repository.save(new SecretStoreSettings(tenant.getId(), provider, writes,
                                    parameters, this.values.sealCredentials(tenant, credentials),
                                    current.map(SecretStoreSettings::created).orElse(now), now))))
                            .doOnNext(s -> log.info("Tenant {}: external vault {} registered (writes: {})", tenant.getId(), provider, writes))
                            .then(Mono.defer(() -> view(tenant)));
                });
    }

    // --- remove ------------------------------------------------------------------------------------

    @Override
    public Mono<Boolean> delete(Tenant tenant) {
        return asTenantAdmin(tenant, Mono.defer(() -> this.repository.findByTenant(tenant.getId())
                .flatMap(current -> this.secrets.countData(tenant, TenantSecretValues.EXTERNAL_PREFIX)
                        .flatMap(c -> c[0] > 0
                                ? Mono.<Boolean>error(StandardErrorCodes.SECRET_STORE_IN_USE.conflict(c[0], current.provider()))
                                : this.repository.deleteByTenant(tenant.getId())))
                .filter(Boolean::booleanValue)));
    }

    // --- verify ----------------------------------------------------------------------------------

    @Override
    public Mono<Map<String, Object>> check(Tenant tenant) {
        return asTenantAdmin(tenant, Mono.defer(() -> this.repository.findByTenant(tenant.getId())
                .flatMap(s -> {
                    long start = System.nanoTime();
                    return Mono.defer(() -> this.values.bounded(this.values.adapter(s.provider()).check(this.values.connection(tenant, s)), s.provider()))
                            .then(Mono.fromCallable(() -> checkResult(s.provider(), true, start, null, null)))
                            .onErrorResume(InternalException.class, e -> Mono.just(checkResult(s.provider(), false, start,
                                    e.getError() == null ? null : e.getError().getCode(), e.getError() == null ? null : e.getError().getMessage())))
                            .onErrorResume(FeatureDisabledException.class, e -> Mono.just(checkResult(s.provider(), false, start,
                                    FeatureDisabledException.CODE, e.getMessage())));
                })
                .switchIfEmpty(Mono.fromCallable(() -> checkResult(SecretStoreSettings.DATABASE, true, System.nanoTime(), null, null)))));
    }

    private static Map<String, Object> checkResult(String provider, boolean ok, long start, String code, String message) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", ok);
        result.put("provider", provider);
        result.put("duration_ms", (System.nanoTime() - start) / 1_000_000);
        if (code != null) {
            result.put("code", code);
        }
        if (message != null) {
            result.put("message", message);
        }
        return result;
    }

    // --- migrate --------------------------------------------------------------------------------------

    @Override
    public Mono<Map<String, Object>> migrate(Tenant tenant, Mono<Map<String, Object>> body) {
        return asTenantAdmin(tenant, Mono.defer(() -> body.defaultIfEmpty(Map.of()).flatMap(b -> {
            String to = text(b, "to");
            if (!SecretStoreSettings.EXTERNAL.equals(to) && !SecretStoreSettings.DATABASE.equals(to)) {
                return Mono.error(StandardErrorCodes.SECRET_STORE_INVALID.wrapAsException("to must be external or database"));
            }
            return this.repository.findByTenant(tenant.getId())
                    .switchIfEmpty(Mono.error(() -> StandardErrorCodes.SECRET_STORE_NOT_CONFIGURED.conflict(
                            "The tenant has no external secret store: designate it first (PUT /secret-store)")))
                    .flatMap(settings -> doMigrate(tenant, settings, to));
        })));
    }

    private Mono<Map<String, Object>> doMigrate(Tenant tenant, SecretStoreSettings settings, String to) {
        AtomicLong moved = new AtomicLong();
        AtomicLong skipped = new AtomicLong();
        List<Map<String, Object>> failures = new ArrayList<>();
        boolean toExternal = SecretStoreSettings.EXTERNAL.equals(to);
        return this.secrets.findSecrets(tenant)
                .concatMap(secret -> {
                    String stored = secret.getData();
                    if (stored == null || TenantSecretValues.isExternal(stored) == toExternal) {
                        skipped.incrementAndGet();
                        return Mono.empty();
                    }
                    return moveOne(tenant, settings, secret, toExternal)
                            .doOnNext(written -> (written ? moved : skipped).incrementAndGet())
                            .onErrorResume(e -> {
                                String code = e instanceof InternalException ie && ie.getError() != null ? ie.getError().getCode()
                                        : e instanceof FeatureDisabledException ? FeatureDisabledException.CODE : "UNKNOWN";
                                log.warn("Tenant {}: secret {} was not moved to {} ({})", tenant.getId(), secret.getId(), to, code);
                                synchronized (failures) {
                                    Map<String, Object> failure = new LinkedHashMap<>();
                                    failure.put("secret_id", secret.getId());
                                    failure.put("code", code);
                                    failures.add(failure);
                                }
                                return Mono.empty();
                            });
                })
                .then(Mono.defer(() -> counts(tenant)))
                .map(counts -> {
                    Map<String, Object> result = new LinkedHashMap<>();
                    result.put("to", to);
                    result.put("moved", moved.get());
                    result.put("skipped", skipped.get());
                    result.put("failed", (long) failures.size());
                    result.put("failures", List.copyOf(failures));
                    result.put("values", counts);
                    log.info("Tenant {}: migration of secrets to {}: {} moved, {} skipped, {} failed",
                            tenant.getId(), to, moved.get(), skipped.get(), failures.size());
                    return result;
                });
    }

    /** True if the row was rewritten; false if it had changed in the meantime (the value will be taken up again next pass). */
    private Mono<Boolean> moveOne(Tenant tenant, SecretStoreSettings settings, Secret secret, boolean toExternal) {
        String stored = secret.getData();
        return this.values.open(tenant, secret.getId(), stored)
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.SECRET_STORE_VALUE_MISSING.badGateway(settings.provider(), secret.getId())))
                .flatMap(clear -> toExternal
                        ? this.values.sealExternal(tenant, settings, secret.getId(), clear)
                        : Mono.fromCallable(() -> this.values.sealInDatabase(tenant, secret.getId(), clear)))
                .flatMap(next -> this.secrets.replaceData(tenant, secret.getId(), stored, next)
                        .flatMap(written -> {
                            if (!written) {
                                // a concurrent write won: the copy just put there is useless
                                return (toExternal ? this.values.forget(tenant, next).onErrorResume(e -> Mono.empty()) : Mono.<Void>empty())
                                        .thenReturn(false);
                            }
                            // the value has left the external vault: it does not stay there
                            return (toExternal ? Mono.<Void>empty() : this.values.forget(tenant, stored).onErrorResume(e -> {
                                log.warn("Tenant {}: secret {} is brought back into the database but remains in the external vault", tenant.getId(), secret.getId());
                                return Mono.empty();
                            })).thenReturn(true);
                        }));
    }

    // --- body ---------------------------------------------------------------------------------------

    private static String text(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof String s)) {
            throw StandardErrorCodes.SECRET_STORE_INVALID.wrapAsException(key + " must be a string");
        }
        return s.isBlank() ? null : s.strip();
    }

    /** A map of strings; an empty value is "not given". */
    private static Map<String, String> strings(Map<String, Object> body, String key, int maxValue) {
        Object value = body.get(key);
        if (value == null) {
            return Map.of();
        }
        if (!(value instanceof Map<?, ?> map)) {
            throw StandardErrorCodes.SECRET_STORE_INVALID.wrapAsException(key + " must be an object of strings");
        }
        if (map.size() > 32) {
            throw StandardErrorCodes.SECRET_STORE_INVALID.wrapAsException(key + " has too many entries");
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : map.entrySet()) {
            if (!(e.getKey() instanceof String k) || !KEY.matcher(k).matches()) {
                throw StandardErrorCodes.SECRET_STORE_INVALID.wrapAsException(key + ": invalid key");
            }
            if (e.getValue() == null) {
                continue;
            }
            if (!(e.getValue() instanceof String v)) {
                throw StandardErrorCodes.SECRET_STORE_INVALID.wrapAsException(key + "." + k + " must be a string");
            }
            if (v.length() > maxValue) {
                throw StandardErrorCodes.SECRET_STORE_INVALID.wrapAsException(key + "." + k + " is too long");
            }
            if (!v.isBlank()) {
                result.put(k, v.strip());
            }
        }
        return result;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
