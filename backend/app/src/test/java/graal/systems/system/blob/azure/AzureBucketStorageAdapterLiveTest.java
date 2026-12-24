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
 * The journey of an Azure bucket ({@link AzureBucketScenario}) against a REAL storage account, through the
 * real service and the real Entra ID. Skipped without variables (CI, ordinary workstation); never a secret as an
 * argument or in the repository: the values are READ from files (mode 600) named by the environment.
 *
 * <pre>
 * GRAAL_AZURE_LIVE_CONTAINER_URL=https://&lt;account&gt;.blob.core.windows.net/&lt;container&gt;
 * GRAAL_AZURE_LIVE_ACCOUNT_KEY_FILE=/path/to/account-key           # account key, and/or:
 * GRAAL_AZURE_LIVE_TENANT_ID=&lt;guid&gt; GRAAL_AZURE_LIVE_CLIENT_ID=&lt;guid&gt;
 * GRAAL_AZURE_LIVE_CLIENT_SECRET_FILE=/path/to/principal-secret    # service principal (Storage Blob Data Contributor)
 * ./mvnw -pl app test -Dtest=AzureBucketStorageAdapterLiveTest -Dsurefire.failIfNoSpecifiedTests=false
 * </pre>
 *
 * Each run works under a new base ({@code graal-live-<uuid>}) and leaves it empty.
 */
class AzureBucketStorageAdapterLiveTest {

    private static final Tenant TENANT = tenant();

    @Test
    @DisplayName("real storage account, account key")
    void withAccountKey() throws Exception {
        String container = env("GRAAL_AZURE_LIVE_CONTAINER_URL");
        String keyFile = env("GRAAL_AZURE_LIVE_ACCOUNT_KEY_FILE");
        Assumptions.assumeTrue(container != null && keyFile != null, "GRAAL_AZURE_LIVE_CONTAINER_URL and GRAAL_AZURE_LIVE_ACCOUNT_KEY_FILE absent: skipped");
        AzureUri uri = new AzureUri();
        uri.setPath(container + "/graal-live-" + UUID.randomUUID());
        uri.setAccountKey("secret-key");
        AzureBucketScenario.run(adapter(Map.of("secret-key", read(keyFile))), TENANT, bucket(uri));
    }

    @Test
    @DisplayName("real storage account, Entra ID service principal")
    void withServicePrincipal() throws Exception {
        String container = env("GRAAL_AZURE_LIVE_CONTAINER_URL");
        String tenantId = env("GRAAL_AZURE_LIVE_TENANT_ID");
        String clientId = env("GRAAL_AZURE_LIVE_CLIENT_ID");
        String secretFile = env("GRAAL_AZURE_LIVE_CLIENT_SECRET_FILE");
        Assumptions.assumeTrue(container != null && tenantId != null && clientId != null && secretFile != null,
                "GRAAL_AZURE_LIVE_TENANT_ID, _CLIENT_ID and _CLIENT_SECRET_FILE absent: skipped");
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
