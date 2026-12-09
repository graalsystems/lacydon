// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.storage.secret.external;

import graal.systems.core.BadGatewayException;
import graal.systems.core.InternalException;
import graal.systems.system.SecretStoreConnection;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.CreateSecretRequest;
import software.amazon.awssdk.services.secretsmanager.model.CreateSecretResponse;
import software.amazon.awssdk.services.secretsmanager.model.DeleteSecretRequest;
import software.amazon.awssdk.services.secretsmanager.model.DeleteSecretResponse;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueRequest;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueResponse;
import software.amazon.awssdk.services.secretsmanager.model.InvalidRequestException;
import software.amazon.awssdk.services.secretsmanager.model.PutSecretValueRequest;
import software.amazon.awssdk.services.secretsmanager.model.PutSecretValueResponse;
import software.amazon.awssdk.services.secretsmanager.model.ResourceNotFoundException;
import software.amazon.awssdk.services.secretsmanager.model.RestoreSecretRequest;
import software.amazon.awssdk.services.secretsmanager.model.RestoreSecretResponse;
import software.amazon.awssdk.services.secretsmanager.model.SecretsManagerException;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AWS Secrets Manager (ADR 0095) contre un DOUBLE du client du SDK : création, remplacement, suppression programmée et
 * restauration, refus nommés. Aucun vrai compte AWS n'a servi (registre des écarts, F8.11b).
 */
class AwsSecretsManagerSecretStoreAdapterTest {

    /** Le faux service : secrets vivants, secrets programmés pour suppression, panne forcée. */
    static final class FakeSecretsManager implements SecretsManagerClient {
        final Map<String, String> secrets = new ConcurrentHashMap<>();
        final Map<String, String> scheduled = new ConcurrentHashMap<>();
        volatile RuntimeException failure;

        private void fail() {
            if (this.failure != null) {
                throw this.failure;
            }
        }

        @Override
        public PutSecretValueResponse putSecretValue(PutSecretValueRequest r) {
            fail();
            if (this.scheduled.containsKey(r.secretId())) {
                throw InvalidRequestException.builder().message("You can't perform this operation on the secret because it was marked for deletion.").build();
            }
            if (!this.secrets.containsKey(r.secretId())) {
                throw ResourceNotFoundException.builder().message("Secrets Manager can't find the specified secret.").build();
            }
            this.secrets.put(r.secretId(), r.secretString());
            return PutSecretValueResponse.builder().name(r.secretId()).build();
        }

        @Override
        public CreateSecretResponse createSecret(CreateSecretRequest r) {
            fail();
            this.secrets.put(r.name(), r.secretString());
            return CreateSecretResponse.builder().name(r.name()).build();
        }

        @Override
        public GetSecretValueResponse getSecretValue(GetSecretValueRequest r) {
            fail();
            String value = this.secrets.get(r.secretId());
            if (value == null) {
                throw ResourceNotFoundException.builder().message("Secrets Manager can't find the specified secret.").build();
            }
            return GetSecretValueResponse.builder().name(r.secretId()).secretString(value).build();
        }

        @Override
        public DeleteSecretResponse deleteSecret(DeleteSecretRequest r) {
            fail();
            assertThat(r.recoveryWindowInDays()).isEqualTo(7L);
            String value = this.secrets.remove(r.secretId());
            if (value == null) {
                throw ResourceNotFoundException.builder().message("not found").build();
            }
            this.scheduled.put(r.secretId(), value);
            return DeleteSecretResponse.builder().name(r.secretId()).build();
        }

        @Override
        public RestoreSecretResponse restoreSecret(RestoreSecretRequest r) {
            fail();
            this.secrets.put(r.secretId(), this.scheduled.remove(r.secretId()));
            return RestoreSecretResponse.builder().name(r.secretId()).build();
        }

        @Override
        public String serviceName() {
            return "secretsmanager";
        }

        @Override
        public void close() {
        }
    }

    final FakeSecretsManager fake = new FakeSecretsManager();
    final AwsSecretsManagerSecretStoreAdapter adapter = new AwsSecretsManagerSecretStoreAdapter(c -> this.fake);

    static SecretStoreConnection connection() {
        return new SecretStoreConnection("aws-secrets-manager", "energie-demo", Map.of("region", "eu-west-3"),
                Map.of("access_key_id", "AKIAEXEMPLEDETEST", "secret_access_key", "cle-secrete-de-test"));
    }

    static String code(Throwable e) {
        return ((InternalException) e).getError().getCode();
    }

    @Test
    @DisplayName("créer, remplacer, relire, supprimer (7 jours), réécrire un nom programmé (restauré d'abord)")
    void roundTrip() {
        SecretStoreConnection c = connection();
        adapter.validate(c);
        String ref = adapter.write(c, "s1", "v1").block();
        assertThat(ref).isEqualTo("graal/energie-demo/s1");
        adapter.write(c, "s1", "v2").block();
        assertThat(adapter.read(c, ref).block()).isEqualTo("v2");
        adapter.delete(c, ref).block();
        assertThat(fake.scheduled).containsKey(ref);
        assertThatThrownBy(() -> adapter.read(c, ref).block()).satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_VALUE_MISSING"));
        adapter.delete(c, ref).block(); // déjà programmé : pas une erreur
        adapter.write(c, "s1", "v3").block();
        assertThat(fake.secrets).containsEntry(ref, "v3");
        adapter.check(c).block();
        assertThat(fake.secrets).containsKey("graal/energie-demo/check");
    }

    @Test
    @DisplayName("refus et pannes nommés (502) ; jamais le message du SDK")
    void failuresAreNamed() {
        SecretStoreConnection c = connection();
        fake.failure = (RuntimeException) SecretsManagerException.builder().statusCode(400)
                .awsErrorDetails(AwsErrorDetails.builder().errorCode("UnrecognizedClientException").errorMessage("The security token included in the request is invalid.").build())
                .build();
        assertThatThrownBy(() -> adapter.read(c, "graal/energie-demo/s1").block())
                .isInstanceOf(BadGatewayException.class)
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_DENIED"))
                .hasMessageNotContaining("security token");
        fake.failure = (RuntimeException) SecretsManagerException.builder().statusCode(400)
                .awsErrorDetails(AwsErrorDetails.builder().errorCode("ThrottlingException").build()).build();
        assertThatThrownBy(() -> adapter.read(c, "graal/energie-demo/s1").block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_UNAVAILABLE"));
        fake.failure = SdkClientException.create("Unable to execute HTTP request: Connect timed out");
        assertThatThrownBy(() -> adapter.write(c, "s1", "v").block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_UNAVAILABLE"))
                .hasMessageNotContaining("timed out");
    }

    @Test
    @DisplayName("validation : région, clé d'accès requise, chaîne par défaut = identité ambiante, référence forgée refusée")
    void validation() {
        assertThatThrownBy(() -> adapter.validate(new SecretStoreConnection("aws-secrets-manager", "t", Map.of("region", "paris"), Map.of())))
                .hasMessageContaining("region");
        assertThatThrownBy(() -> adapter.validate(new SecretStoreConnection("aws-secrets-manager", "t", Map.of("region", "eu-west-3"), Map.of())))
                .hasMessageContaining("access_key_id");
        assertThatThrownBy(() -> adapter.validate(new SecretStoreConnection("aws-secrets-manager", "t",
                Map.of("region", "eu-west-3", "endpoint", "http://169.254.169.254"), Map.of())))
                .hasMessageContaining("unknown parameter endpoint");
        SecretStoreConnection chain = new SecretStoreConnection("aws-secrets-manager", "t", Map.of("region", "eu-west-3", "auth", "default-chain"), Map.of());
        adapter.validate(chain);
        assertThat(adapter.usesAmbientIdentity(chain)).isTrue();
        assertThat(adapter.usesAmbientIdentity(connection())).isFalse();
        assertThatThrownBy(() -> adapter.read(connection(), "graal/../x").block()).satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_INVALID"));
        assertThat(connection().toString()).doesNotContain("cle-secrete-de-test");
    }
}
