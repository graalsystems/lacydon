package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.system.SecretStoreConnection;
import graal.systems.system.SecretStoreSettings;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.ExternalSecretStoreAdapter;
import graal.systems.system.adapter.SecretStoreRepositoryAdapter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeoutException;

/**
 * The value of a tenant secret ({@code s_system.secret.data}), wherever it lives (ADR 0095).
 *
 * <ul>
 *   <li><strong>On write</strong>: into the tenant's external vault if it has one and its writes go there
 *       ({@code writes: external}) — the column only keeps the reference
 *       {@value #EXTERNAL_PREFIX}{@code <provider>:<ref>}; otherwise sealed in the database
 *       ({@link TenantSecretStore}, ADR 0015).</li>
 *   <li><strong>On read</strong>: by the SHAPE of the value — {@code ext:} in the external vault, the rest by
 *     the
 *       database vault (which returns as is a value it does not recognize). A database where both forms coexist
 *       is read without migration.</li>
 * </ul>
 *
 * <p>Every call to the external vault is bounded ({@code graal.secrets.external.timeout}) and its failures are
 * explicit
 * (502); no cache of clear values.</p>
 */
@Slf4j
@Service
public class TenantSecretValues {

    public static final String EXTERNAL_PREFIX = "ext:v1:";

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, String>> MAP = new TypeReference<>() {
    };

    private final TenantSecretStore store;
    private final SecretStoreRepositoryAdapter settings;
    private final org.springframework.beans.factory.ObjectProvider<ExternalSecretStoreAdapter> adapterProvider;
    private volatile Map<String, ExternalSecretStoreAdapter> adapters;
    private final Duration timeout;

    @org.springframework.beans.factory.annotation.Autowired
    public TenantSecretValues(TenantSecretStore store, SecretStoreRepositoryAdapter settings,
                              org.springframework.beans.factory.ObjectProvider<ExternalSecretStoreAdapter> adapters,
                              @Value("${graal.secrets.external.timeout:PT20S}") Duration timeout) {
        this.store = store;
        this.settings = settings;
        this.adapterProvider = adapters;
        this.timeout = timeout;
    }

    /** Outside Spring (tests): given providers. */
    public TenantSecretValues(TenantSecretStore store, SecretStoreRepositoryAdapter settings,
                              java.util.List<ExternalSecretStoreAdapter> adapters, Duration timeout) {
        this.store = store;
        this.settings = settings;
        this.adapterProvider = null;
        this.timeout = timeout;
        Map<String, ExternalSecretStoreAdapter> map = new HashMap<>();
        adapters.forEach(a -> map.put(a.provider(), a));
        this.adapters = Map.copyOf(map);
    }

    public static boolean isExternal(String stored) {
        return stored != null && stored.startsWith(EXTERNAL_PREFIX);
    }

    /** True if the value is already in a stored form (sealed in the database or external reference): it is not resealed. */
    public boolean isSealed(String stored) {
        return stored != null && (isExternal(stored) || this.store.isSealed(stored));
    }

    /** The sealing key of a secret in the database (AES-GCM associated data): stable and specific to the secret. */
    public static String databaseKey(String secretId) {
        return "secret/" + secretId;
    }

    /** Seals the value where the tenant's writes go, returns what must be stored in the column. */
    public Mono<String> seal(Tenant tenant, String secretId, String plaintext) {
        if (plaintext == null) {
            return Mono.empty();
        }
        return this.settings.findByTenant(tenant.getId())
                .filter(SecretStoreSettings::writesExternal)
                .flatMap(s -> sealExternal(tenant, s, secretId, plaintext))
                .switchIfEmpty(Mono.fromCallable(() -> sealInDatabase(tenant, secretId, plaintext)));
    }

    public String sealInDatabase(Tenant tenant, String secretId, String plaintext) {
        return this.store.seal(tenant, databaseKey(secretId), plaintext);
    }

    public Mono<String> sealExternal(Tenant tenant, SecretStoreSettings settings, String secretId, String plaintext) {
        SecretStoreConnection connection = connection(tenant, settings);
        ExternalSecretStoreAdapter adapter = adapter(settings.provider());
        return bounded(adapter.write(connection, secretId, plaintext), settings.provider())
                .map(reference -> EXTERNAL_PREFIX + settings.provider() + ":" + reference);
    }

    /** The clear text of a stored value; empty if the value is. */
    public Mono<String> open(Tenant tenant, String secretId, String stored) {
        if (stored == null) {
            return Mono.empty();
        }
        if (!isExternal(stored)) {
            return Mono.fromCallable(() -> this.store.open(tenant, databaseKey(secretId), stored));
        }
        return externalOf(tenant, stored).flatMap(target ->
                bounded(target.adapter().read(target.connection(), target.reference()), target.connection().provider()));
    }

    /** Deletes the value from the external vault; no effect for a value in the database. */
    public Mono<Void> forget(Tenant tenant, String stored) {
        if (!isExternal(stored)) {
            return Mono.empty();
        }
        return externalOf(tenant, stored).flatMap(target ->
                bounded(target.adapter().delete(target.connection(), target.reference()), target.connection().provider()));
    }

    /** The provider of an external reference ({@code azure-key-vault}…), {@code null} otherwise. */
    public static String providerOf(String stored) {
        if (!isExternal(stored)) {
            return null;
        }
        String rest = stored.substring(EXTERNAL_PREFIX.length());
        int colon = rest.indexOf(':');
        return colon < 0 ? rest : rest.substring(0, colon);
    }

    record ExternalTarget(ExternalSecretStoreAdapter adapter, SecretStoreConnection connection, String reference) {
    }

    private Mono<ExternalTarget> externalOf(Tenant tenant, String stored) {
        String provider = providerOf(stored);
        String reference = stored.substring(EXTERNAL_PREFIX.length() + provider.length() + 1);
        return this.settings.findByTenant(tenant.getId())
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.SECRET_STORE_NOT_CONFIGURED.conflict(
                        "A secret value lives in an external secret store (" + provider + ") but the tenant has none: designate it again (PUT /secret-store)")))
                .flatMap(s -> {
                    if (!provider.equals(s.provider())) {
                        return Mono.error(StandardErrorCodes.SECRET_STORE_NOT_CONFIGURED.conflict(
                                "A secret value lives in a " + provider + " store but the tenant designates " + s.provider()));
                    }
                    return Mono.just(new ExternalTarget(adapter(provider), connection(tenant, s), reference));
                });
    }

    /**
     * The providers, resolved on first use: disabled by its flag ({@code system.jdbc-secret-storage}), the port
     * only has a 501 stub, which has no name.
     */
    private Map<String, ExternalSecretStoreAdapter> adapters() {
        Map<String, ExternalSecretStoreAdapter> resolved = this.adapters;
        if (resolved == null) {
            Map<String, ExternalSecretStoreAdapter> map = new HashMap<>();
            this.adapterProvider.orderedStream().forEach(a -> {
                try {
                    map.put(a.provider(), a);
                } catch (RuntimeException stub) {
                    // 501 stub of a disabled module
                }
            });
            resolved = Map.copyOf(map);
            this.adapters = resolved;
        }
        return resolved;
    }

    ExternalSecretStoreAdapter adapter(String provider) {
        ExternalSecretStoreAdapter adapter = adapters().get(provider);
        if (adapter == null) {
            throw new graal.systems.core.FeatureDisabledException("secret-store/" + provider);
        }
        return adapter;
    }

    /** The vault connection: parameters and credentials opened by the database vault. */
    public SecretStoreConnection connection(Tenant tenant, SecretStoreSettings settings) {
        return new SecretStoreConnection(settings.provider(), tenant.getId(), settings.parameters(), openCredentials(tenant, settings));
    }

    public Map<String, String> openCredentials(Tenant tenant, SecretStoreSettings settings) {
        if (settings.sealedCredentials() == null || settings.sealedCredentials().isBlank()) {
            return Map.of();
        }
        String json = this.store.open(tenant, SecretStoreSettings.credentialsKey(tenant.getId()), settings.sealedCredentials());
        return new HashMap<>(JSON.readValue(json, MAP));
    }

    /** The vault's credentials, sealed IN THE DATABASE (one value), or {@code null} if there are none. */
    public String sealCredentials(Tenant tenant, Map<String, String> credentials) {
        if (credentials == null || credentials.isEmpty()) {
            return null;
        }
        return this.store.seal(tenant, SecretStoreSettings.credentialsKey(tenant.getId()), JSON.writeValueAsString(credentials));
    }

    /** Bounds the call; an exceeded timeout is an unreachable vault (502), never a 500. */
    <T> Mono<T> bounded(Mono<T> call, String provider) {
        return call.timeout(this.timeout)
                .onErrorMap(TimeoutException.class, e -> StandardErrorCodes.SECRET_STORE_UNAVAILABLE.badGateway(provider,
                        "no answer within " + this.timeout.toSeconds() + " s"))
                // Safety net: a failure that the adapter did not name remains a vault that does not serve, not an anonymous 500.
                // Only the TYPE of the error is stated (an SDK message may cite a signed URL, never a credential,
                // but nothing guarantees it).
                .onErrorMap(e -> !(e instanceof graal.systems.core.InternalException) && !(e instanceof graal.systems.core.FeatureDisabledException),
                        e -> {
                            log.warn("External vault {}: unnamed failure ({})", provider, e.getClass().getName());
                            return StandardErrorCodes.SECRET_STORE_UNAVAILABLE.badGateway(provider, e.getClass().getSimpleName());
                        });
    }
}
