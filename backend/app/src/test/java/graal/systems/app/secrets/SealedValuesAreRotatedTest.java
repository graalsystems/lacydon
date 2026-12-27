package graal.systems.app.secrets;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A value sealed where the root rotation does not look is lost when the old root is removed, after a report that
 * said {@code complete}. Every class that seals is listed here with the columns its values end up in, and each
 * column is one that {@link TenantSecretsRotation} walks.
 */
class SealedValuesAreRotatedTest {

    private static final Path SOURCES = Path.of("src/main/java/graal/systems");

    /** A call that seals: on the vault, or on one of the helpers that wrap it. */
    private static final Pattern SEALS = Pattern.compile(
            "(?:\\.|::)(?:seal|sealInto|sealPassword|sealNewPassword|sealInDatabase|sealCredentials|sealExternal)\\b(?=\\s*[(,)])");

    private static final String TENANT_METADATA = "s_tenant.tenant.metadata";
    private static final String APPROVAL = "s_ai.agent_approval.body_sealed";
    private static final String SECRET = "s_system.secret.data";
    private static final String STORE_CREDENTIALS = "s_system.secret_store.credentials";
    private static final String GIT_PASSWORD = "s_system.job.options:repository.password";
    private static final String SIGNUP_PASSWORD = "s_support.ticket.details:contact.password";
    private static final Set<String> KUBECONFIGS = Set.of("s_system.infrastructure.target:kubeconfig", "s_system.device.target:kubeconfig");
    private static final Set<String> INFRASTRUCTURE_METADATA = Set.of("s_system.infrastructure.metadata",
            "s_system.infrastructure_tenant_configuration.metadata");

    /** Class → where the rotation takes its values. */
    private static final Map<String, Set<String>> SEALERS = Map.ofEntries(
            Map.entry("ai/domain/AgentGovernanceManager", Set.of(APPROVAL)),
            Map.entry("ai/domain/LlmAdminManager", Set.of("s_ai.llm_provider.api_key")),
            Map.entry("billing/domain/InvoiceSigningKeys", Set.of("s_billing.signing_key.private_key")),
            Map.entry("billing/payment/ManualPaymentProviderAdapterImpl", Set.of("s_billing.sepa_mandate.iban")),
            Map.entry("iam/domain/IdentityManager", Set.of("s_iam.identity.secret")),
            Map.entry("iam/jdbc/R2DbcLocalIdentityProviderRepositoryAdapterImpl", Set.of("s_iam.identity_provider.client_secret")),
            Map.entry("support/SubscriptionTicketSecrets", Set.of(SIGNUP_PASSWORD)),
            Map.entry("support/domain/SignupSepaMandate", Set.of("s_support.ticket.details:payment_method.metadata.sepa_sealed_iban")),
            Map.entry("support/domain/TicketManager", Set.of(SIGNUP_PASSWORD)),
            Map.entry("support/jdbc/SubscriptionTicketPasswordSealing", Set.of(SIGNUP_PASSWORD)),
            Map.entry("system/domain/JobManager", Set.of(GIT_PASSWORD)),
            Map.entry("system/domain/SasGitPasswords", Set.of(GIT_PASSWORD)),
            Map.entry("system/domain/SecretManager", Set.of(SECRET)),
            Map.entry("system/domain/SecretStoreManager", Set.of(SECRET, STORE_CREDENTIALS)),
            Map.entry("system/domain/TenantSecretValues", Set.of(SECRET, STORE_CREDENTIALS)),
            Map.entry("system/domain/TriggerManager", Set.of("s_system.run_trigger.secret")),
            Map.entry("system/domain/notifications/NotificationSecrets", Set.of("s_system.notification_secret.secret")),
            Map.entry("system/storage/job/jdbc/InfrastructureMetadataSealing", INFRASTRUCTURE_METADATA),
            Map.entry("system/storage/job/jdbc/InfrastructureMetadataSecrets", INFRASTRUCTURE_METADATA),
            Map.entry("system/storage/job/jdbc/KubeconfigSealing", KUBECONFIGS),
            Map.entry("system/storage/job/jdbc/R2dbcDeviceRepositoryAdapterImpl", KUBECONFIGS),
            Map.entry("system/storage/job/jdbc/R2dbcInfrastructureRepositoryAdapterImpl", KUBECONFIGS),
            Map.entry("tenant/adapter/kubernetes/CephTenantPlatformAdapter", Set.of(TENANT_METADATA)),
            Map.entry("tenant/adapter/kubernetes/MinioTenantPlatformAdapter", Set.of(TENANT_METADATA)),
            Map.entry("tenant/identity/keycloak/KeycloakTenantIdentityAdapter", Set.of(TENANT_METADATA)),
            Map.entry("tenant/jdbc/TenantMetadataSecrets", Set.of(TENANT_METADATA)),
            // The vault itself: it hands the value back to its caller.
            Map.entry("vault/RoutingTenantSecretStore", Set.of()));

    @Test
    @DisplayName("every class that seals is listed with the columns of its values")
    void everySealerIsListed() throws IOException {
        Set<String> found;
        try (Stream<Path> files = Files.walk(SOURCES)) {
            found = files.filter(p -> p.toString().endsWith(".java")).filter(SealedValuesAreRotatedTest::seals)
                    .map(p -> SOURCES.relativize(p).toString().replace(".java", ""))
                    .collect(Collectors.toCollection(TreeSet::new));
        }
        assertThat(found)
                .as("a class seals a value: add the column it is written to to TenantSecretsRotation (or the value is lost "
                        + "when an old root is removed), cover it in TenantSecretsRotationContextTest, then list the class here")
                .containsExactlyInAnyOrderElementsOf(SEALERS.keySet());
    }

    @Test
    @DisplayName("every listed column is one that the rotation walks")
    void everyListedColumnIsWalked() {
        Set<String> walked = TenantSecretsRotation.LOCATIONS.stream()
                .map(l -> l.table() + "." + l.column() + (l.jsonPath() == null ? "" : ":" + l.jsonPath()))
                .collect(Collectors.toCollection(TreeSet::new));
        // The three free JSON objects, walked field by field.
        walked.add(TENANT_METADATA);
        walked.addAll(INFRASTRUCTURE_METADATA);
        assertThat(walked).containsAll(SEALERS.values().stream().flatMap(Set::stream).toList());
    }

    @Test
    @DisplayName("the pattern sees a call on the vault and on its helpers, and not a key name")
    void thePatternSeesASealer() {
        assertThat(List.of("this.secrets.seal(tenant, key, text)", "tenantSecretStore.sealInto (tenant, key, text)",
                "this.values.sealInDatabase(tenant, id, text)", "map(store::seal)"))
                .allMatch(code -> SEALS.matcher(code).find());
        assertThat(List.of("AgentGovernanceManager.sealKey(id)", "flux(module::sealedValues)", "store.reseal(tenant, key, stored)"))
                .noneMatch(code -> SEALS.matcher(code).find());
    }

    private static boolean seals(Path file) {
        try {
            String code = Arrays.stream(Files.readString(file).split("\n"))
                    .filter(line -> !line.strip().startsWith("*") && !line.strip().startsWith("//"))
                    .collect(Collectors.joining("\n"));
            return SEALS.matcher(code).find();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
