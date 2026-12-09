package graal.systems.iam.jdbc;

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


import org.springframework.test.context.ActiveProfiles;
import com.ninja_squad.dbsetup.DbSetup;
import com.ninja_squad.dbsetup.DbSetupTracker;
import com.ninja_squad.dbsetup.destination.Destination;
import com.ninja_squad.dbsetup.operation.CompositeOperation;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.iam.adapter.LocalUserRepositoryAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.UUID;

import static com.ninja_squad.dbsetup.Operations.deleteAllFrom;
import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("jdbc-iam-test")
@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = RepositoryTestConfiguration.class)
public class R2DbcLocalUserRepositoryAdapterImplIntegrationTests {

    private static DbSetupTracker TRACKER = new DbSetupTracker();

    @Autowired
    private Destination destination;

    @Autowired
    private LocalUserRepositoryAdapter localUserRepositoryAdapter;

    @BeforeEach
    public void init() {
        TRACKER.launchIfNecessary(new DbSetup(this.destination, CompositeOperation.sequenceOf(deleteAllFrom("s_iam.user"))));
    }

    @Test
    public void findUserById() {

        // Given
        Tenant tenant = getTenant();
        User user = this.localUserRepositoryAdapter.createUser(tenant, getUser()).block();

        // When
        User result = this.localUserRepositoryAdapter.findUserById(tenant, user.getId()).block();

        // Then — le mot de passe n'est jamais stocké (f625d9c4) : seul le masque revient de la base.
        assertThat(result).usingRecursiveComparison().ignoringFields("password").isEqualTo(user);
        assertThat(result.getPassword()).isEqualTo(graal.systems.iam.jdbc.R2DbcLocalUserRepositoryAdapterImpl.STORED_PASSWORD);
    }

    /**
     * Prénom et nom sont facultatifs au contrat et nullables en base : un `bind(nom, null)` levait
     * avant toute requête, et `POST /users` sans prénom rendait 400 (mesuré le 2026-10-29, fournisseur
     * Terraform, dont la ressource utilisateur ne porte que le nom de connexion).
     */
    @Test
    public void aUserWithoutFirstnameNorLastnameIsSavedAndUpdated() {

        // Given
        Tenant tenant = getTenant();
        User user = getUser();
        user.setId("sans-nom");
        user.setUsername("sans-nom");
        user.setFirstname(null);
        user.setLastname(null);

        // When
        this.localUserRepositoryAdapter.createUser(tenant, user).block();
        User saved = this.localUserRepositoryAdapter.findUserById(tenant, "sans-nom").block();
        saved.setEmail("autre@example.com");
        this.localUserRepositoryAdapter.updateUser(tenant, saved).block();
        User result = this.localUserRepositoryAdapter.findUserById(tenant, "sans-nom").block();

        // Then
        assertThat(result.getFirstname()).isNull();
        assertThat(result.getLastname()).isNull();
        assertThat(result.getEmail()).isEqualTo("autre@example.com");
    }

    /**
     * `description` est au contrat depuis le legacy, mais aucune colonne ne la portait : l'API l'ignorait sans un mot
     * (relevé le 2026-11-01). Elle est désormais écrite à la création et à la mise à jour.
     */
    @Test
    public void theDescriptionIsSavedAndUpdated() {

        // Given
        Tenant tenant = getTenant();
        User user = getUser();
        user.setId("avec-description");
        user.setUsername("avec-description");
        user.setDescription("équipe data");

        // When
        this.localUserRepositoryAdapter.createUser(tenant, user).block();
        User saved = this.localUserRepositoryAdapter.findUserById(tenant, "avec-description").block();
        String created = saved.getDescription();
        saved.setDescription("équipe plateforme");
        this.localUserRepositoryAdapter.updateUser(tenant, saved).block();
        User result = this.localUserRepositoryAdapter.findUserById(tenant, "avec-description").block();

        // Then
        assertThat(created).isEqualTo("équipe data");
        assertThat(result.getDescription()).isEqualTo("équipe plateforme");
    }

    /**
     * Revue sécurité de #1035 : la modification de sa propre fiche réécrivait toute la ligne lue au début de la
     * requête — un verrouillage posé entre-temps par un administrateur était effacé. {@code updateProfile} n'écrit
     * que le profil et rend la ligne telle qu'elle est.
     */
    @Test
    public void updateProfileKeepsALockPutInTheMeantime() {

        // Given : la fiche lue par la requête de l'utilisatrice, puis verrouillée par un administrateur
        Tenant tenant = getTenant();
        User user = getUser();
        user.setId("profil-concurrent");
        user.setUsername("profil-concurrent");
        user.setLocked(false);
        this.localUserRepositoryAdapter.createUser(tenant, user).block();
        User stale = this.localUserRepositoryAdapter.findUserById(tenant, "profil-concurrent").block();
        User admin = this.localUserRepositoryAdapter.findUserById(tenant, "profil-concurrent").block();
        admin.setLocked(true);
        admin.setEmail("verrouillee@example.com");
        this.localUserRepositoryAdapter.updateUser(tenant, admin).block();

        // When
        stale.setLastname("Après");
        stale.setDescription("nouvelle description");
        stale.setUpdated(Instant.now().truncatedTo(ChronoUnit.MICROS));
        User returned = this.localUserRepositoryAdapter.updateProfile(tenant, stale).block();
        User result = this.localUserRepositoryAdapter.findUserById(tenant, "profil-concurrent").block();

        // Then
        assertThat(result.getLastname()).isEqualTo("Après");
        assertThat(result.getDescription()).isEqualTo("nouvelle description");
        assertThat(result.isLocked()).isTrue();
        assertThat(result.getEmail()).isEqualTo("verrouillee@example.com");
        assertThat(returned.isLocked()).isTrue();
        assertThat(returned.getEmail()).isEqualTo("verrouillee@example.com");
    }

    @Test
    public void deleteUserByUser() {

        // Given
        Tenant tenant = getTenant();
        User user = this.localUserRepositoryAdapter.createUser(tenant, getUser()).block();

        // When
        this.localUserRepositoryAdapter.deleteUserById(tenant, user.getId()).block();
        User result = this.localUserRepositoryAdapter.findUserById(tenant, user.getId()).block();

        // Then
        assertThat(result).isNull();
    }

    private User getUser() {
        User user = new User();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        user.setId(UUID.randomUUID().toString());
        user.setCreated(now);
        user.setRemoteUserId("unknown");
        user.setUpdated(now);
        user.setId("Test");
        user.setFirstname("First");
        user.setPassword("password");
        user.setEmail("email");
        user.setLastname("Test");
        user.setUsername("Test");
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        user.setMetadata(metadata);
        return user;
    }

    private Tenant getTenant() {
        Tenant tenant = new Tenant();
        tenant.setId("platform-demo-azure");
        return tenant;
    }
}
