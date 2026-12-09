package graal.systems.billing.domain;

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

import graal.systems.billing.Invoice;
import graal.systems.billing.adapter.InvoiceRepositoryAdapter;
import graal.systems.core.*;
import graal.systems.core.date.DefaultInstantFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(MockitoExtension.class)
public class InvoiceManagerTests {

    @Mock
    private InvoiceRepositoryAdapter invoiceRepositoryAdapter;

    private Tenant tenant;

    private InvoiceManager invoiceManager;

    @BeforeEach
    public void before() {
        Mockito.reset(this.invoiceRepositoryAdapter);
        this.invoiceManager = new InvoiceManager(new PlatformRuleOnly(), this.invoiceRepositoryAdapter, new DefaultInstantFactory(),
                Mockito.mock(graal.systems.billing.adapter.UsageRepositoryAdapter.class),
                Mockito.mock(graal.systems.billing.adapter.PriceRepositoryAdapter.class),
                Mockito.mock(graal.systems.billing.adapter.SubscriptionRepositoryAdapter.class),
                Mockito.mock(graal.systems.billing.port.PaymentMethodManagerInputPort.class),
                Mockito.mock(graal.systems.billing.adapter.IdentifierGeneratorRepositoryAdapter.class),
                Mockito.mock(graal.systems.billing.adapter.MessageSenderAdapter.class),
                new InvoicePdfRenderer(), new BillingProperties(), InvoiceGenerationTest.NO_TRANSACTION,
                Mockito.mock(graal.systems.billing.adapter.LocalTransactionRepositoryAdapter.class),
                new InvoiceSigner(), TestSigning.keys(new BillingProperties()));
        this.tenant = new Tenant();
        this.tenant.setId("xxx");
    }

    @AfterEach
    public void after() {
        Mockito.verifyNoMoreInteractions(this.invoiceRepositoryAdapter);
    }

    @Test
    public void findInvoiceByInvoiceId_notFound() {

        // Given
        String invoiceId = "invoice-id";
        Mockito.when(this.invoiceRepositoryAdapter.findInvoiceById(this.tenant, invoiceId)).thenReturn(Mono.empty());

        // When
        // la lecture d'une facture est réservée à /tenant/admin (2026-10-05) : l'administrateur de la plateforme l'a
        Mono<Invoice> mono = this.invoiceManager.findInvoiceByInvoiceId(this.tenant, invoiceId)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(platformAdministrator()));

        // Then
        StepVerifier
                .create(mono)
                .expectComplete()
                .verify();
        Mockito.verify(this.invoiceRepositoryAdapter).findInvoiceById(this.tenant, invoiceId);
    }

    @Test
    public void findInvoiceByInvoiceId() {

        // Given
        String invoiceId = "invoice-id";

        Invoice invoice = new Invoice();
        Map<String, Object> res = new HashMap<>();
        res.put("key1", "value1");
        Metadata metadata = new Metadata();
        metadata.any().putAll(res);
        invoice.setMetadata(metadata);
        Mockito.when(this.invoiceRepositoryAdapter.findInvoiceById(this.tenant, invoiceId)).thenReturn(Mono.just(invoice));

        // When
        // la lecture d'une facture est réservée à /tenant/admin (2026-10-05) : l'administrateur de la plateforme l'a
        Mono<Invoice> mono = this.invoiceManager.findInvoiceByInvoiceId(this.tenant, invoiceId)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(platformAdministrator()));

        // Then
        Invoice expectedInvoice = new Invoice();
        expectedInvoice.setMetadata(metadata);

        StepVerifier
                .create(mono)
                .expectNext(expectedInvoice)
                .expectComplete()
                .verify();
        Mockito.verify(this.invoiceRepositoryAdapter).findInvoiceById(this.tenant, invoiceId);
    }

    /**
     * La génération revient (L01, 2026-10-10) : un administrateur de la plateforme passe le contrôle et
     * atteint la garde « une facture par mois » — ici une facture existe déjà pour la période, rien
     * d'autre n'est lu ni écrit. La génération complète : {@code InvoiceGenerationTest}.
     */
    @Test
    public void createInvoice_asAdmin_reachesTheGeneration() {
        Invoice existing = new Invoice();
        existing.setId("GS1");
        Mockito.when(this.invoiceRepositoryAdapter.findInvoiceForPeriod(Mockito.eq(this.tenant), Mockito.any())).thenReturn(Mono.just(existing));

        // When
        Mono<Invoice> mono = this.invoiceManager.createInvoice(this.tenant, Optional.of(java.time.YearMonth.of(2026, 9)))
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                        platformAdministrator()));

        // Then
        StepVerifier
                .create(mono)
                .expectErrorSatisfies(e -> {
                    assertThat(e).isInstanceOf(InternalException.class);
                    assertThat(((InternalException) e).getError().getCode()).isEqualTo("INVOICE_ALREADY_EXISTS");
                })
                .verify();
        Mockito.verify(this.invoiceRepositoryAdapter).findInvoiceForPeriod(this.tenant, Instant.parse("2026-09-01T00:00:00Z"));
    }

    /** Le contrôle d'accès reste en tête : un non-administrateur garde le refus d'avant. */
    @Test
    public void createInvoice_asTenantUser_isStillUnauthorized() {

        // When
        Mono<Invoice> mono = this.invoiceManager.createInvoice(this.tenant, Optional.empty())
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                        machineToken("https://sso/realms/tenant-xxx", false)));

        // Then
        StepVerifier
                .create(mono)
                .expectErrorSatisfies(e -> {
                    assertThat(e).isInstanceOf(InternalException.class);
                    assertThat(e).isNotInstanceOf(FeatureDisabledException.class);
                })
                .verify();
    }

    /**
     * Le cœur du lot du 2026-10-03 : un jeton MACHINE du realm admin, SANS le rôle platform-admin (une
     * Application ou une identité de job du locataire graal-admin), n'est plus administrateur. Avant, le
     * seul émetteur suffisait.
     */
    @Test
    public void createInvoice_asAdminRealmMachineWithoutPlatformRole_isUnauthorized() {
        Mono<Invoice> mono = this.invoiceManager.createInvoice(this.tenant, Optional.empty())
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                        machineToken("https://sso/" + SharedConstants.ADMIN_REALM_FULL, false)));
        StepVerifier.create(mono)
                .expectErrorSatisfies(e -> assertThat(e).isNotInstanceOf(FeatureDisabledException.class))
                .verify();
    }

    /** Le jeton machine de la plateforme (rôle platform-admin) reste administrateur. */
    @Test
    public void createInvoice_asPlatformMachineToken_reachesTheGeneration() {
        Invoice existing = new Invoice();
        existing.setId("GS1");
        Mockito.when(this.invoiceRepositoryAdapter.findInvoiceForPeriod(Mockito.eq(this.tenant), Mockito.any())).thenReturn(Mono.just(existing));
        Mono<Invoice> mono = this.invoiceManager.createInvoice(this.tenant, Optional.empty())
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                        machineToken("https://sso/" + SharedConstants.ADMIN_REALM_FULL, true)));
        StepVerifier.create(mono)
                .expectErrorSatisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("INVOICE_ALREADY_EXISTS"))
                .verify();
        Mockito.verify(this.invoiceRepositoryAdapter).findInvoiceForPeriod(Mockito.eq(this.tenant), Mockito.any());
    }

    /** Un utilisateur du locataire plateforme, résolu par la chaîne de sécurité ({@code isAdmin}). */
    private static graal.systems.core.InternalAuthentication platformAdministrator() {
        return new graal.systems.core.InternalAuthentication("graal-admin", graal.systems.core.AuthenticationType.USER,
                new graal.systems.core.User(), jwt("https://sso/" + SharedConstants.ADMIN_REALM_FULL, false), java.util.List.of(), true, "");
    }

    private static graal.systems.core.InternalAuthentication machineToken(String issuer, boolean platformRole) {
        return new graal.systems.core.InternalAuthentication("xxx", graal.systems.core.AuthenticationType.CLIENT,
                null, jwt(issuer, platformRole), java.util.List.of(), false, "");
    }

    private static Jwt jwt(String issuer, boolean platformRole) {
        Jwt.Builder builder = Jwt.withTokenValue("token")
                .header("alg", "RS256")
                .issuer(issuer)
                .subject("sub")
                .claim("azp", "un-client")
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(300));
        if (platformRole) {
            builder.claim("realm_access", java.util.Map.of("roles", java.util.List.of("platform-admin")));
        }
        return builder.build();
    }

    /** La vraie règle d'AbstractRbacService ; aucune affectation en base. */
    private static final class PlatformRuleOnly extends graal.systems.security.rbac.AbstractRbacService {
        @Override
        public Mono<Void> assign(Tenant tenant, String roleId, String principalType, String principalId, String resourceType, String resourceId) {
            return Mono.empty();
        }

        @Override
        public Mono<Boolean> hasPermission(Tenant tenant, graal.systems.security.rbac.Scope scope, String principalType, String principalId) {
            return Mono.just(false);
        }
    }

    @Test
    public void findInvoiceByInvoiceId_asMemberWithoutRight_isRefused() {
        // un membre du locataire, sans affectation : la facture ne se lit pas (ReadsRequireAPermissionTest)
        Mono<Invoice> mono = this.invoiceManager.findInvoiceByInvoiceId(this.tenant, "inv-1")
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(machineToken("https://sso/realms/tenant-xxx", false)));
        StepVerifier.create(mono).expectError().verify();
    }
}
