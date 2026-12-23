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

        // Then — the password is never stored (f625d9c4): only the mask comes back from the database.
        assertThat(result).usingRecursiveComparison().ignoringFields("password").isEqualTo(user);
        assertThat(result.getPassword()).isEqualTo(graal.systems.iam.jdbc.R2DbcLocalUserRepositoryAdapterImpl.STORED_PASSWORD);
    }

    /**
     * First and last name are optional in the contract and nullable in the database: a `bind(name, null)` threw
     * before any query, and `POST /users` without a first name returned 400 (measured on 2026-10-29, Terraform
     * provider, whose user resource carries only the login name).
     */
    @Test
    public void aUserWithoutFirstnameNorLastnameIsSavedAndUpdated() {

        // Given
        Tenant tenant = getTenant();
        User user = getUser();
        user.setId("without-name");
        user.setUsername("without-name");
        user.setFirstname(null);
        user.setLastname(null);

        // When
        this.localUserRepositoryAdapter.createUser(tenant, user).block();
        User saved = this.localUserRepositoryAdapter.findUserById(tenant, "without-name").block();
        saved.setEmail("other@example.com");
        this.localUserRepositoryAdapter.updateUser(tenant, saved).block();
        User result = this.localUserRepositoryAdapter.findUserById(tenant, "without-name").block();

        // Then
        assertThat(result.getFirstname()).isNull();
        assertThat(result.getLastname()).isNull();
        assertThat(result.getEmail()).isEqualTo("other@example.com");
    }

    /**
     * `description` has been in the contract since the legacy code, but no column carried it: the API ignored it
     * without a word (noted on 2026-11-01). It is now written on creation and on update.
     */
    @Test
    public void theDescriptionIsSavedAndUpdated() {

        // Given
        Tenant tenant = getTenant();
        User user = getUser();
        user.setId("with-description");
        user.setUsername("with-description");
        user.setDescription("data team");

        // When
        this.localUserRepositoryAdapter.createUser(tenant, user).block();
        User saved = this.localUserRepositoryAdapter.findUserById(tenant, "with-description").block();
        String created = saved.getDescription();
        saved.setDescription("platform team");
        this.localUserRepositoryAdapter.updateUser(tenant, saved).block();
        User result = this.localUserRepositoryAdapter.findUserById(tenant, "with-description").block();

        // Then
        assertThat(created).isEqualTo("data team");
        assertThat(result.getDescription()).isEqualTo("platform team");
    }

    /**
     * Security review of #1035: editing one's own record rewrote the whole row read at the start of the
     * request — a lock placed in the meantime by an administrator was erased. {@code updateProfile} writes only
     * the profile and returns the row as it is.
     */
    @Test
    public void updateProfileKeepsALockPutInTheMeantime() {

        // Given: the record read by the user's request, then locked by an administrator
        Tenant tenant = getTenant();
        User user = getUser();
        user.setId("profile-concurrent");
        user.setUsername("profile-concurrent");
        user.setLocked(false);
        this.localUserRepositoryAdapter.createUser(tenant, user).block();
        User stale = this.localUserRepositoryAdapter.findUserById(tenant, "profile-concurrent").block();
        User admin = this.localUserRepositoryAdapter.findUserById(tenant, "profile-concurrent").block();
        admin.setLocked(true);
        admin.setEmail("verrouillee@example.com");
        this.localUserRepositoryAdapter.updateUser(tenant, admin).block();

        // When
        stale.setLastname("After");
        stale.setDescription("new description");
        stale.setUpdated(Instant.now().truncatedTo(ChronoUnit.MICROS));
        User returned = this.localUserRepositoryAdapter.updateProfile(tenant, stale).block();
        User result = this.localUserRepositoryAdapter.findUserById(tenant, "profile-concurrent").block();

        // Then
        assertThat(result.getLastname()).isEqualTo("After");
        assertThat(result.getDescription()).isEqualTo("new description");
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
