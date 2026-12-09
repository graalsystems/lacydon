package graal.systems.system.storage.secret.external;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.RemovalListener;
import graal.systems.core.InternalException;
import graal.systems.system.SecretStoreConnection;
import graal.systems.system.adapter.ExternalSecretStoreAdapter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.InvalidRequestException;
import software.amazon.awssdk.services.secretsmanager.model.ResourceNotFoundException;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * AWS Secrets Manager (ADR 0095), par le SDK AWS v2 déjà embarqué (BOM AWS) et son client HTTP synchrone
 * {@code url-connection}, appelé hors des fils de Reactor. Authentification par clé d'accès, ou par la chaîne par
 * défaut — l'identité du pod, fermée par défaut ({@code graal.secrets.external.ambient-identity}). Seule la région se
 * choisit : l'adresse du service en découle, aucune URL n'est donnée par le locataire.
 *
 * <p>Une valeur : le secret {@code <name_prefix>/<locataire>/<id du secret>}. Supprimer programme la suppression
 * (fenêtre de récupération de 7 jours) ; réécrire un nom programmé le restaure d'abord. La sonde est gardée.</p>
 */
@Component
public class AwsSecretsManagerSecretStoreAdapter implements ExternalSecretStoreAdapter {

    public static final String PROVIDER = "aws-secrets-manager";

    static final Set<String> PARAMETERS = Set.of("region", "auth", "name_prefix");
    private static final Pattern REGION = Pattern.compile("[a-z]{2}(-gov|-iso[a-z]?)?-[a-z]+-\\d{1,2}");
    private static final Pattern PREFIX = Pattern.compile("[A-Za-z0-9_+=.@-]{1,64}");
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9/_+=.@-]{1,512}");
    private static final Set<String> DENIED = Set.of("AccessDeniedException", "UnrecognizedClientException",
            "InvalidSignatureException", "ExpiredTokenException", "InvalidClientTokenId", "IncompleteSignature");

    private final Function<SecretStoreConnection, SecretsManagerClient> factory;
    private final Cache<String, SecretsManagerClient> clients = CacheBuilder.newBuilder()
            .maximumSize(200).expireAfterAccess(1, TimeUnit.HOURS)
            .removalListener((RemovalListener<String, SecretsManagerClient>) n -> {
                if (n.getValue() != null) {
                    n.getValue().close();
                }
            })
            .build();

    @Autowired
    public AwsSecretsManagerSecretStoreAdapter() {
        this(AwsSecretsManagerSecretStoreAdapter::sdkClient);
    }

    /** Tests : la fabrique du client (doublé). */
    AwsSecretsManagerSecretStoreAdapter(Function<SecretStoreConnection, SecretsManagerClient> factory) {
        this.factory = factory;
    }

    @Override
    public String provider() {
        return PROVIDER;
    }

    @Override
    public List<String> storeIdentity() {
        return List.of("region");
    }

    @Override
    public boolean usesAmbientIdentity(SecretStoreConnection c) {
        return "default-chain".equals(c.parameter("auth", "access-key"));
    }

    @Override
    public void validate(SecretStoreConnection c) {
        ExternalSecretStoreErrors.onlyKnown(c.parameters(), PARAMETERS);
        if (c.parameter("region") == null || !REGION.matcher(c.parameter("region")).matches()) {
            throw ExternalSecretStoreErrors.invalid("region must be an AWS region (eu-west-3…)");
        }
        prefix(c);
        switch (c.parameter("auth", "access-key")) {
            case "access-key" -> {
                if (c.credential("access_key_id") == null || c.credential("secret_access_key") == null) {
                    throw ExternalSecretStoreErrors.invalid("auth access-key requires the credentials access_key_id and secret_access_key");
                }
            }
            case "default-chain" -> {
            }
            default -> throw ExternalSecretStoreErrors.invalid("auth must be access-key or default-chain");
        }
    }

    private static String prefix(SecretStoreConnection c) {
        String prefix = c.parameter("name_prefix", "graal");
        if (!PREFIX.matcher(prefix).matches()) {
            throw ExternalSecretStoreErrors.invalid("name_prefix must be letters, digits and _+=.@- (64 at most)");
        }
        return prefix;
    }

    static String name(SecretStoreConnection c, String secretId) {
        return prefix(c) + "/" + ExternalSecretStoreErrors.safe(c.tenantId()) + "/" + ExternalSecretStoreErrors.safe(secretId);
    }

    // --- appels --------------------------------------------------------------------------------------

    @Override
    public Mono<String> write(SecretStoreConnection c, String secretId, String value) {
        String name = name(c, secretId);
        return blocking(() -> {
            SecretsManagerClient client = client(c);
            try {
                client.putSecretValue(b -> b.secretId(name).secretString(value));
            } catch (ResourceNotFoundException absent) {
                client.createSecret(b -> b.name(name).secretString(value)
                        .description("graal: secret value of tenant " + c.tenantId()));
            } catch (InvalidRequestException scheduled) {
                // programmé pour suppression (migration aller, retour, aller) : restaurer, puis écrire
                client.restoreSecret(b -> b.secretId(name));
                client.putSecretValue(b -> b.secretId(name).secretString(value));
            }
            return name;
        }, null);
    }

    @Override
    public Mono<String> read(SecretStoreConnection c, String reference) {
        checkName(reference);
        return blocking(() -> client(c).getSecretValue(b -> b.secretId(reference)).secretString(), reference);
    }

    @Override
    public Mono<Void> delete(SecretStoreConnection c, String reference) {
        checkName(reference);
        return blocking(() -> {
            try {
                client(c).deleteSecret(b -> b.secretId(reference).recoveryWindowInDays(7L));
            } catch (ResourceNotFoundException | InvalidRequestException alreadyGone) {
                // déjà absent, ou déjà programmé pour suppression
            }
            return Boolean.TRUE;
        }, reference).then();
    }

    @Override
    public Mono<Void> check(SecretStoreConnection c) {
        String probe = "graal-check-" + UUID.randomUUID();
        return write(c, "check", probe)
                .flatMap(name -> read(c, name))
                .flatMap(back -> probe.equals(back) ? Mono.<Void>empty()
                        : Mono.error(ExternalSecretStoreErrors.unavailable(PROVIDER, "the probe value read back differs")));
    }

    private static void checkName(String reference) {
        if (reference == null || !NAME.matcher(reference).matches() || reference.contains("..")) {
            throw ExternalSecretStoreErrors.invalid("malformed reference");
        }
    }

    private static <T> Mono<T> blocking(Callable<T> call, String reference) {
        return Mono.fromCallable(call)
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorMap(e -> named(e, reference));
    }

    /** Le nom de l'échec : jamais le message du SDK. */
    static Throwable named(Throwable e, String reference) {
        if (e instanceof InternalException) {
            return e;
        }
        if (e instanceof ResourceNotFoundException && reference != null) {
            return ExternalSecretStoreErrors.missing(PROVIDER, reference);
        }
        if (e instanceof AwsServiceException s) {
            String code = s.awsErrorDetails() == null ? null : s.awsErrorDetails().errorCode();
            if (s.statusCode() == 401 || s.statusCode() == 403 || (code != null && DENIED.contains(code))) {
                return ExternalSecretStoreErrors.denied(PROVIDER, code == null ? "HTTP " + s.statusCode() : code);
            }
            return ExternalSecretStoreErrors.unavailable(PROVIDER, code == null ? "HTTP " + s.statusCode() : code);
        }
        if (e instanceof SdkClientException) {
            return ExternalSecretStoreErrors.unavailable(PROVIDER, "cannot reach the service (" + e.getClass().getSimpleName() + ")");
        }
        return ExternalSecretStoreErrors.unavailable(PROVIDER, e.getClass().getSimpleName());
    }

    private SecretsManagerClient client(SecretStoreConnection c) {
        try {
            return this.clients.get(c.fingerprint(), () -> this.factory.apply(c));
        } catch (ExecutionException | com.google.common.util.concurrent.UncheckedExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw cause instanceof RuntimeException r ? r : new IllegalStateException(cause);
        }
    }

    static SecretsManagerClient sdkClient(SecretStoreConnection c) {
        AwsCredentialsProvider credentials = "default-chain".equals(c.parameter("auth", "access-key"))
                ? DefaultCredentialsProvider.builder().build()
                : StaticCredentialsProvider.create(AwsBasicCredentials.create(c.credential("access_key_id"), c.credential("secret_access_key")));
        return SecretsManagerClient.builder()
                .region(Region.of(c.parameter("region")))
                .credentialsProvider(credentials)
                .httpClient(UrlConnectionHttpClient.builder()
                        .connectionTimeout(Duration.ofSeconds(5))
                        .socketTimeout(Duration.ofSeconds(15))
                        .build())
                .build();
    }
}
