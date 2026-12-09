package graal.systems.security.rbac;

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

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mockito;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = SpringConfig.class)
public class RbacSecurityTest {

    // Boot 4 : @MockitoBean (org.springframework.boot.test.mock.mockito) a ete supprime,
    // remplace par @MockitoBean de spring-test (meme reinitialisation apres chaque test).
    //
    // C6 : le simule etait le client Feign PermissionApiClient (clients-iam), supprime avec le
    // module clients. Ce test n'a jamais verifie le transport HTTP (voir la javadoc de
    // PermissionClientRbacService) : la source des permissions est desormais une interface de
    // test, PermissionLookup, avec la meme signature. Le simule AssignmentApiClient, jamais
    // appele, disparait.
    @MockitoBean
    private PermissionLookup permissionApiClient;

    private NoticeMessageService messageService;

    NoticeMessage m1 = new NoticeMessage("0", "00000");
    NoticeMessage m2 = new NoticeMessage("1", "11111");
    NoticeMessage m3 = new NoticeMessage("2", "22222");

    Tenant tenant;

    @AfterEach
    public void after() {
        Mockito.verifyNoMoreInteractions(this.permissionApiClient);
    }

    @BeforeEach
    public void before() {
        Mockito.reset(this.permissionApiClient);

        this.tenant = new Tenant();
        this.tenant.setId("tenant-id");

        this.messageService = new NoticeMessageService(new PermissionClientRbacService(this.permissionApiClient));


        this.messageService.internalSave(m1);
        this.messageService.internalSave(m2);
        this.messageService.internalSave(m3);

        Mockito.lenient().when(this.permissionApiClient.findPermissions(this.tenant.getId(), "noticemessage", this.m1.getId(), "user", "arthur"))
                .thenReturn(Arrays.asList("/message/read"))
        ;
        Mockito.lenient().when(this.permissionApiClient.findPermissions(this.tenant.getId(), "noticemessage", "4", "user", "vincent"))
                .thenReturn(Arrays.asList("/message/read", "/message/admin"))
        ;
    }

    @Test
    @DisplayName("User 'nobody' should not access")
    @WithMockInternalUser(username = "nobody")
    public void findAllButNobodyShouldNotAccess() {
        List<NoticeMessage> messages = this.messageService.findAll(this.tenant).collectList().block();
        assertThat(messages).isEmpty();
        Mockito.verify(this.permissionApiClient).findPermissions(this.tenant.getId(), "noticemessage", this.m1.getId(), "user", "nobody");
        Mockito.verify(this.permissionApiClient).findPermissions(this.tenant.getId(), "noticemessage", this.m2.getId(), "user", "nobody");
        Mockito.verify(this.permissionApiClient).findPermissions(this.tenant.getId(), "noticemessage", this.m3.getId(), "user", "nobody");
    }

    @Test
    @DisplayName("User 'nobody' should not access to m1")
    @WithMockInternalUser(username = "nobody")
    public void findByIdButNobodyShouldNotAccess() {
        try {
            this.messageService.findById(this.tenant, this.m1.getId()).block();
            fail();
        } catch (Exception e) {
            // Don't care
        }
        Mockito.verify(this.permissionApiClient).findPermissions(this.tenant.getId(), "noticemessage", this.m1.getId(), "user", "nobody");
    }

    @Test
    @DisplayName("User 'arthur' with RBAC '/message/read' on m1 should only see m1")
    @WithMockInternalUser(username = "arthur")
    public void findAllButShouldAccessWithAcl() {
        List<NoticeMessage> messages = this.messageService.findAll(this.tenant).collectList().block();
        assertThat(messages).hasSize(1).containsExactly(this.m1);
        Mockito.verify(this.permissionApiClient).findPermissions(this.tenant.getId(), "noticemessage", this.m1.getId(), "user", "arthur");
        Mockito.verify(this.permissionApiClient).findPermissions(this.tenant.getId(), "noticemessage", this.m2.getId(), "user", "arthur");
        Mockito.verify(this.permissionApiClient).findPermissions(this.tenant.getId(), "noticemessage", this.m3.getId(), "user", "arthur");
    }

    @Test
    @DisplayName("User 'arthur' with RBAC '/message/read' on m1 should not see m2")
    @WithMockInternalUser(username = "arthur")
    public void findByIdButShouldNotAccessWithAcl() {
        try {
            this.messageService.findById(this.tenant, this.m2.getId()).block();
            fail();
        } catch (Exception e) {
            // Don't care
        }
        Mockito.verify(this.permissionApiClient).findPermissions(this.tenant.getId(), "noticemessage", this.m2.getId(), "user", "arthur");
    }

    @Test
    @DisplayName("User 'arthur' with RBAC '/message/read' on m1 should see m1")
    @WithMockInternalUser(username = "arthur")
    public void findByIdButShouldAccessWithAcl() {
        NoticeMessage message = this.messageService.findById(this.tenant, this.m1.getId()).block();
        assertThat(message).isNotNull();
        Mockito.verify(this.permissionApiClient).findPermissions(this.tenant.getId(), "noticemessage", this.m1.getId(), "user", "arthur");
    }

    @Test
    @DisplayName("User 'arthur' with RBAC '/message/read' on m1 should not edit m1")
    @WithMockInternalUser(username = "arthur")
    public void saveButShouldNotAccessWithAcl() {
        try {
            this.messageService.save(this.tenant, new NoticeMessage("4", "000000")).block();
            fail();
        } catch (Exception e) {
            // Don't care
        }
        Mockito.verify(this.permissionApiClient).findPermissions(this.tenant.getId(), "noticemessage", "4", "user", "arthur");
    }

    @Test
    @DisplayName("User 'vincent' with RBAC '/message/admin' on id 4 should edit")
    @WithMockInternalUser(username = "vincent")
    public void saveButShouldAccessWithAcl() {
        NoticeMessage message = this.messageService.save(this.tenant, new NoticeMessage("4", "000000")).block();
        assertThat(message).isNotNull();
        Mockito.verify(this.permissionApiClient).findPermissions(this.tenant.getId(), "noticemessage", "4", "user", "vincent");
    }

    /**
     * Le service sous test : {@link AbstractRbacService}, dont les permissions viennent du client
     * simule. Ce test eprouvait la logique d'{@code AbstractRbacService} a travers
     * {@code RemoteRbacServiceImpl}, supprime au chantier C3 (2026-09-27) : en production il etait
     * masque par {@code LocalRbacServiceImpl} ({@code @Primary}, iam/domain) et n'etait injecte
     * nulle part. Le transport HTTP ne faisait pas partie de ce qui est verifie ici.
     */
    /** La source des permissions simulee : la signature de l'ancien PermissionApiClient#findPermissions. */
    interface PermissionLookup {
        List<String> findPermissions(String tenantId, String resourceType, String resourceId,
                                     String principalType, String principalId);
    }

    private static final class PermissionClientRbacService extends AbstractRbacService {

        private final PermissionLookup permissionApiClient;

        private PermissionClientRbacService(PermissionLookup permissionApiClient) {
            this.permissionApiClient = permissionApiClient;
        }

        @Override
        public Mono<Void> assign(Tenant tenant, String roleId, String principalType, String principalId,
                                 String resourceType, String resourceId) {
            return Mono.error(new UnsupportedOperationException("hors du perimetre de ce test"));
        }

        @Override
        public Mono<Boolean> hasPermission(Tenant tenant, Scope scope, String principalType, String principalId) {
            return Mono.fromCallable(() -> {
                List<String> permissions = this.permissionApiClient.findPermissions(
                        tenant.getId(), scope.getType(), scope.getId(), principalType, principalId);
                if (permissions != null) {
                    return checkPermissions(scope.getPermission(), permissions);
                }
                return false;
            });
        }
    }
}
