package graal.systems.system.storage.secret.external;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.azure.core.credential.TokenCredential;
import com.azure.core.exception.ClientAuthenticationException;
import com.azure.core.exception.HttpResponseException;
import com.azure.core.http.HttpClient;
import com.azure.core.http.jdk.httpclient.JdkHttpClientBuilder;
import com.azure.core.http.policy.ExponentialBackoffOptions;
import com.azure.core.http.policy.RetryOptions;
import com.azure.identity.AzureAuthorityHosts;
import com.azure.identity.ClientSecretCredentialBuilder;
import com.azure.identity.ManagedIdentityCredentialBuilder;
import com.azure.security.keyvault.secrets.SecretAsyncClient;
import com.azure.security.keyvault.secrets.SecretClientBuilder;
import com.azure.security.keyvault.secrets.models.KeyVaultSecret;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import graal.systems.core.InternalException;
import graal.systems.system.SecretStoreConnection;
import graal.systems.system.adapter.ExternalSecretStoreAdapter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Azure Key Vault (ADR 0095), through the official SDK ({@code azure-security-keyvault-secrets}, {@code
 * azure-identity}) and the JDK's HTTP client. Authentication by service principal ({@code tenant_id}, {@code
 * client_id}, {@code client_secret}) or by managed identity — the pod's identity, closed by default
 * ({@code graal.secrets.external.ambient-identity}).
 *
 * <p>Only Azure's Key Vault domains are allowed ({@code *.vault.azure.net} and the sovereign clouds): a vault
 * URL cannot target another host. The authentication authority derives from it (Azure China, US Government).</p>
 *
 * <p>One value: the secret {@code <name_prefix>-<secret id>}; replacing it creates a version of it. Deleting is
 * SOFT (vault retention): rewriting a deleted name restores it first. The probe ({@code <name_prefix>-check}) is
 * kept, for the same reason.</p>
 */
@Slf4j
@Component
public class AzureKeyVaultSecretStoreAdapter implements ExternalSecretStoreAdapter {

    public static final String PROVIDER = "azure-key-vault";

    static final Set<String> PARAMETERS = Set.of("vault_url", "auth", "tenant_id", "client_id", "name_prefix");
    static final Pattern VAULT_URL = Pattern.compile(
            "^https://([a-z0-9-]{3,24})\\.(vault\\.azure\\.net|vault\\.azure\\.cn|vault\\.usgovcloudapi\\.net|vault\\.microsoftazure\\.de|managedhsm\\.azure\\.net)/?$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern GUID = Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Pattern PREFIX = Pattern.compile("[0-9a-zA-Z-]{1,60}");
    private static final Pattern NAME = Pattern.compile("[0-9a-zA-Z-]{1,127}");

    private final Function<SecretStoreConnection, SecretAsyncClient> factory;
    private final Cache<String, SecretAsyncClient> clients = CacheBuilder.newBuilder()
            .maximumSize(500).expireAfterAccess(1, TimeUnit.HOURS).build();

    @Autowired
    public AzureKeyVaultSecretStoreAdapter() {
        this(AzureKeyVaultSecretStoreAdapter::sdkClient);
    }

    /** Tests: the client factory (HTTP client and identity as test doubles). */
    AzureKeyVaultSecretStoreAdapter(Function<SecretStoreConnection, SecretAsyncClient> factory) {
        this.factory = factory;
    }

    @Override
    public String provider() {
        return PROVIDER;
    }

    @Override
    public List<String> storeIdentity() {
        return List.of("vault_url");
    }

    @Override
    public boolean usesAmbientIdentity(SecretStoreConnection c) {
        return "managed-identity".equals(c.parameter("auth", "client-secret"));
    }

    @Override
    public void validate(SecretStoreConnection c) {
        ExternalSecretStoreErrors.onlyKnown(c.parameters(), PARAMETERS);
        String url = c.parameter("vault_url");
        if (url == null || !VAULT_URL.matcher(url).matches()) {
            throw ExternalSecretStoreErrors.invalid("vault_url must be https://<name>.vault.azure.net (or a sovereign Azure Key Vault domain)");
        }
        prefix(c);
        switch (c.parameter("auth", "client-secret")) {
            case "client-secret" -> {
                if (c.parameter("tenant_id") == null || !GUID.matcher(c.parameter("tenant_id")).matches()
                        || c.parameter("client_id") == null || !GUID.matcher(c.parameter("client_id")).matches()) {
                    throw ExternalSecretStoreErrors.invalid("auth client-secret requires tenant_id and client_id (GUIDs)");
                }
                if (c.credential("client_secret") == null) {
                    throw ExternalSecretStoreErrors.invalid("auth client-secret requires the credential client_secret");
                }
            }
            case "managed-identity" -> {
                if (c.parameter("client_id") != null && !GUID.matcher(c.parameter("client_id")).matches()) {
                    throw ExternalSecretStoreErrors.invalid("client_id of a user-assigned managed identity must be a GUID");
                }
            }
            default -> throw ExternalSecretStoreErrors.invalid("auth must be client-secret or managed-identity");
        }
    }

    private static String prefix(SecretStoreConnection c) {
        String prefix = c.parameter("name_prefix", "graal");
        if (!PREFIX.matcher(prefix).matches()) {
            throw ExternalSecretStoreErrors.invalid("name_prefix must be letters, digits and - (60 at most)");
        }
        return prefix;
    }

    static String name(SecretStoreConnection c, String secretId) {
        String name = (prefix(c) + "-" + secretId).replaceAll("[^0-9a-zA-Z-]", "-");
        return name.length() > 127 ? name.substring(0, 127) : name;
    }

    // --- calls --------------------------------------------------------------------------------------

    @Override
    public Mono<String> write(SecretStoreConnection c, String secretId, String value) {
        String name = name(c, secretId);
        return Mono.defer(() -> client(c).setSecret(name, value))
                .onErrorResume(e -> deletedButRecoverable(e), e -> recoverThenSet(c, name, value))
                .onErrorMap(e -> named(e, null))
                .thenReturn(name);
    }

    private Mono<KeyVaultSecret> recoverThenSet(SecretStoreConnection c, String name, String value) {
        log.info("Azure Key Vault: secret {} had been deleted (retention); it is restored before being rewritten", name);
        return Mono.defer(() -> client(c).beginRecoverDeletedSecret(name).last())
                .then(Mono.defer(() -> client(c).setSecret(name, value)));
    }

    @Override
    public Mono<String> read(SecretStoreConnection c, String reference) {
        checkName(reference);
        return Mono.defer(() -> client(c).getSecret(reference))
                .map(KeyVaultSecret::getValue)
                .onErrorMap(e -> named(e, reference));
    }

    @Override
    public Mono<Void> delete(SecretStoreConnection c, String reference) {
        checkName(reference);
        return Mono.defer(() -> client(c).beginDeleteSecret(reference).next())
                .then()
                .onErrorResume(e -> e instanceof HttpResponseException h && h.getResponse() != null && h.getResponse().getStatusCode() == 404,
                        e -> Mono.empty())
                .onErrorMap(e -> named(e, reference));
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
        if (reference == null || !NAME.matcher(reference).matches()) {
            throw ExternalSecretStoreErrors.invalid("malformed reference");
        }
    }

    private static boolean deletedButRecoverable(Throwable e) {
        return e instanceof HttpResponseException h && h.getResponse() != null && h.getResponse().getStatusCode() == 409
                && String.valueOf(h.getMessage()).contains("ObjectIsDeletedButRecoverable");
    }

    /** The name of the failure: never the SDK's message (it may quote the directory, the URL, the request). */
    static Throwable named(Throwable e, String reference) {
        if (e instanceof InternalException) {
            return e;
        }
        // The directory's refusal arrives wrapped (ClientAuthenticationException) or raw (MsalServiceException: Entra
        // ID ANSWERED with an error, invalid_client…) — measured against a real vault on 2026-10-27, fake secret.
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof ClientAuthenticationException || "com.microsoft.aad.msal4j.MsalServiceException".equals(t.getClass().getName())) {
                return ExternalSecretStoreErrors.denied(PROVIDER, "authentication refused by Microsoft Entra ID or the vault");
            }
        }
        if (e instanceof HttpResponseException h && h.getResponse() != null) {
            return ExternalSecretStoreErrors.ofStatus(PROVIDER, h.getResponse().getStatusCode(), reference);
        }
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return ExternalSecretStoreErrors.unavailable(PROVIDER, "cannot reach the vault (" + root.getClass().getSimpleName() + ")");
    }

    private SecretAsyncClient client(SecretStoreConnection c) {
        try {
            return this.clients.get(c.fingerprint(), () -> this.factory.apply(c));
        } catch (ExecutionException | com.google.common.util.concurrent.UncheckedExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw cause instanceof RuntimeException r ? r : new IllegalStateException(cause);
        }
    }

    /** The SDK client: JDK HTTP client, two retries, authentication authority of the vault's cloud. */
    static SecretAsyncClient sdkClient(SecretStoreConnection c) {
        String url = c.parameter("vault_url");
        HttpClient http = new JdkHttpClientBuilder().connectionTimeout(Duration.ofSeconds(5)).build();
        TokenCredential credential;
        if ("managed-identity".equals(c.parameter("auth", "client-secret"))) {
            ManagedIdentityCredentialBuilder builder = new ManagedIdentityCredentialBuilder().httpClient(http);
            if (c.parameter("client_id") != null) {
                builder.clientId(c.parameter("client_id"));
            }
            credential = builder.build();
        } else {
            credential = new ClientSecretCredentialBuilder()
                    .tenantId(c.parameter("tenant_id"))
                    .clientId(c.parameter("client_id"))
                    .clientSecret(c.credential("client_secret"))
                    .authorityHost(authorityHost(url))
                    .httpClient(http)
                    .build();
        }
        return new SecretClientBuilder()
                .vaultUrl(url)
                .credential(credential)
                .httpClient(http)
                .retryOptions(new RetryOptions(new ExponentialBackoffOptions().setMaxRetries(2)))
                .buildAsyncClient();
    }

    static String authorityHost(String vaultUrl) {
        Matcher m = VAULT_URL.matcher(vaultUrl == null ? "" : vaultUrl);
        String domain = m.matches() ? m.group(2).toLowerCase(Locale.ROOT) : "";
        return switch (domain) {
            case "vault.azure.cn" -> AzureAuthorityHosts.AZURE_CHINA;
            case "vault.usgovcloudapi.net" -> AzureAuthorityHosts.AZURE_GOVERNMENT;
            case "vault.microsoftazure.de" -> AzureAuthorityHosts.AZURE_GERMANY;
            default -> AzureAuthorityHosts.AZURE_PUBLIC_CLOUD;
        };
    }
}
