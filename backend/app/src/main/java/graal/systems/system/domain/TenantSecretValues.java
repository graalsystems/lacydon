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
 * La valeur d'un secret du locataire ({@code s_system.secret.data}), où qu'elle vive (ADR 0095).
 *
 * <ul>
 *   <li><strong>À l'écriture</strong> : dans le coffre externe du locataire s'il en a un et que ses écritures y vont
 *       ({@code writes: external}) — la colonne ne garde que la référence {@value #EXTERNAL_PREFIX}{@code <fournisseur>:<réf>} ;
 *       sinon scellée en base ({@link TenantSecretStore}, ADR 0015).</li>
 *   <li><strong>À la lecture</strong> : par la FORME de la valeur — {@code ext:} dans le coffre externe, le reste par le
 *       coffre en base (qui rend telle quelle une valeur qu'il ne reconnaît pas). Une base où les deux formes coexistent
 *       se lit sans migration.</li>
 * </ul>
 *
 * <p>Tout appel au coffre externe est borné ({@code graal.secrets.external.timeout}) et ses échecs sont nommés (502) ;
 * aucun cache de valeur claire.</p>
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

    /** Hors Spring (tests) : des fournisseurs donnés. */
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

    /** Vrai si la valeur est déjà sous une forme stockée (scellée en base ou référence externe) : on ne la rescelle pas. */
    public boolean isSealed(String stored) {
        return stored != null && (isExternal(stored) || this.store.isSealed(stored));
    }

    /** La clé de scellement d'un secret en base (donnée associée AES-GCM) : stable et propre au secret. */
    public static String databaseKey(String secretId) {
        return "secret/" + secretId;
    }

    /** Scelle la valeur là où vont les écritures du locataire, rend ce qu'il faut ranger dans la colonne. */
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

    /** Le clair d'une valeur stockée ; vide si la valeur l'est. */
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

    /** Supprime la valeur du coffre externe ; sans effet pour une valeur en base. */
    public Mono<Void> forget(Tenant tenant, String stored) {
        if (!isExternal(stored)) {
            return Mono.empty();
        }
        return externalOf(tenant, stored).flatMap(target ->
                bounded(target.adapter().delete(target.connection(), target.reference()), target.connection().provider()));
    }

    /** Le fournisseur d'une référence externe ({@code azure-key-vault}…), {@code null} sinon. */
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
     * Les fournisseurs, résolus au premier usage : coupé par son drapeau ({@code system.jdbc-secret-storage}), le port
     * n'a qu'un bouchon 501, qui n'a pas de nom.
     */
    private Map<String, ExternalSecretStoreAdapter> adapters() {
        Map<String, ExternalSecretStoreAdapter> resolved = this.adapters;
        if (resolved == null) {
            Map<String, ExternalSecretStoreAdapter> map = new HashMap<>();
            this.adapterProvider.orderedStream().forEach(a -> {
                try {
                    map.put(a.provider(), a);
                } catch (RuntimeException stub) {
                    // bouchon 501 d'un module coupé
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

    /** La connexion du coffre : paramètres et identifiants ouverts par le coffre en base. */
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

    /** Les identifiants du coffre, scellés EN BASE (une valeur), ou {@code null} s'il n'y en a pas. */
    public String sealCredentials(Tenant tenant, Map<String, String> credentials) {
        if (credentials == null || credentials.isEmpty()) {
            return null;
        }
        return this.store.seal(tenant, SecretStoreSettings.credentialsKey(tenant.getId()), JSON.writeValueAsString(credentials));
    }

    /** Borne l'appel ; un délai dépassé est un coffre injoignable (502), jamais un 500. */
    <T> Mono<T> bounded(Mono<T> call, String provider) {
        return call.timeout(this.timeout)
                .onErrorMap(TimeoutException.class, e -> StandardErrorCodes.SECRET_STORE_UNAVAILABLE.badGateway(provider,
                        "no answer within " + this.timeout.toSeconds() + " s"))
                // Filet : un échec que l'adaptateur n'a pas nommé reste un coffre qui ne sert pas, pas un 500 anonyme.
                // Seul le TYPE de l'erreur est dit (un message de SDK peut citer une URL signée, jamais un identifiant,
                // mais rien ne le garantit).
                .onErrorMap(e -> !(e instanceof graal.systems.core.InternalException) && !(e instanceof graal.systems.core.FeatureDisabledException),
                        e -> {
                            log.warn("Coffre externe {} : échec non nommé ({})", provider, e.getClass().getName());
                            return StandardErrorCodes.SECRET_STORE_UNAVAILABLE.badGateway(provider, e.getClass().getSimpleName());
                        });
    }
}
