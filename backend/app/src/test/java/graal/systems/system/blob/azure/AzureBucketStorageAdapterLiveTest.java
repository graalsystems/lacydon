package graal.systems.system.blob.azure;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.azure.core.http.HttpClient;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.system.AzureUri;
import graal.systems.system.Bucket;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Le parcours d'un bucket Azure ({@link AzureBucketScenario}) contre un VRAI compte de stockage, par le
 * vrai service et le vrai Entra ID. Sauté sans variables (CI, poste ordinaire) ; jamais de secret en
 * argument ni dans le dépôt : les valeurs sont LUES dans des fichiers (mode 600) nommés par l'environnement.
 *
 * <pre>
 * GRAAL_AZURE_LIVE_CONTAINER_URL=https://&lt;compte&gt;.blob.core.windows.net/&lt;conteneur&gt;
 * GRAAL_AZURE_LIVE_ACCOUNT_KEY_FILE=/chemin/cle-du-compte          # clé du compte, et/ou :
 * GRAAL_AZURE_LIVE_TENANT_ID=&lt;guid&gt; GRAAL_AZURE_LIVE_CLIENT_ID=&lt;guid&gt;
 * GRAAL_AZURE_LIVE_CLIENT_SECRET_FILE=/chemin/secret-du-principal  # principal de service (Storage Blob Data Contributor)
 * ./mvnw -pl app test -Dtest=AzureBucketStorageAdapterLiveTest -Dsurefire.failIfNoSpecifiedTests=false
 * </pre>
 *
 * Chaque exécution travaille sous une base neuve ({@code graal-live-<uuid>}) et la laisse vide.
 */
class AzureBucketStorageAdapterLiveTest {

    private static final Tenant TENANT = tenant();

    @Test
    @DisplayName("vrai compte de stockage, clé du compte")
    void withAccountKey() throws Exception {
        String container = env("GRAAL_AZURE_LIVE_CONTAINER_URL");
        String keyFile = env("GRAAL_AZURE_LIVE_ACCOUNT_KEY_FILE");
        Assumptions.assumeTrue(container != null && keyFile != null, "GRAAL_AZURE_LIVE_CONTAINER_URL et GRAAL_AZURE_LIVE_ACCOUNT_KEY_FILE absents : sauté");
        AzureUri uri = new AzureUri();
        uri.setPath(container + "/graal-live-" + UUID.randomUUID());
        uri.setAccountKey("secret-cle");
        AzureBucketScenario.run(adapter(Map.of("secret-cle", read(keyFile))), TENANT, bucket(uri));
    }

    @Test
    @DisplayName("vrai compte de stockage, principal de service Entra ID")
    void withServicePrincipal() throws Exception {
        String container = env("GRAAL_AZURE_LIVE_CONTAINER_URL");
        String tenantId = env("GRAAL_AZURE_LIVE_TENANT_ID");
        String clientId = env("GRAAL_AZURE_LIVE_CLIENT_ID");
        String secretFile = env("GRAAL_AZURE_LIVE_CLIENT_SECRET_FILE");
        Assumptions.assumeTrue(container != null && tenantId != null && clientId != null && secretFile != null,
                "GRAAL_AZURE_LIVE_TENANT_ID, _CLIENT_ID et _CLIENT_SECRET_FILE absents : sauté");
        AzureUri uri = new AzureUri();
        uri.setPath(container + "/graal-live-" + UUID.randomUUID());
        uri.setTenantId(tenantId);
        uri.setClientId("secret-client-id");
        uri.setClientSecret("secret-client-secret");
        AzureBucketScenario.run(adapter(Map.of("secret-client-id", clientId, "secret-client-secret", read(secretFile))), TENANT, bucket(uri));
    }

    private static AzureBucketStorageAdapter adapter(Map<String, String> secrets) {
        SecretManagerInputPort port = mock(SecretManagerInputPort.class);
        secrets.forEach((id, value) -> {
            Secret secret = new Secret();
            secret.setId(id);
            secret.setData(Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)));
            when(port.findSecretById(any(), eq(id))).thenReturn(Mono.just(secret));
        });
        return new AzureBucketStorageAdapter(port, HttpClient.createDefault(), Clock.systemUTC());
    }

    private static Bucket bucket(AzureUri uri) {
        Bucket bucket = new Bucket();
        bucket.setId("bucket-azure-live");
        bucket.setUri(uri);
        return bucket;
    }

    private static String env(String name) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static String read(String file) throws Exception {
        return Files.readString(Path.of(file), StandardCharsets.UTF_8).strip();
    }

    private static Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        return tenant;
    }
}
