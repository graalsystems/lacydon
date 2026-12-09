package graal.systems.system.storage.job.jdbc;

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
import graal.systems.system.ResourceHistory;
import graal.systems.system.adapter.ResourceHistoryRepositoryAdapter;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static com.ninja_squad.dbsetup.Operations.deleteAllFrom;
import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("jdbc-job-test")
@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = RepositoryTestConfiguration.class)
public class R2dbcResourceHistoryMetadataRepositoryAdapterImplIntegrationTests {

    private static DbSetupTracker TRACKER = new DbSetupTracker();

    @Autowired
    private Destination destination;

    @Autowired
    private ResourceHistoryRepositoryAdapter resourceHistoryRepositoryAdapter;

    @BeforeEach
    public void init() {
        TRACKER.launchIfNecessary(new DbSetup(this.destination, CompositeOperation.sequenceOf(deleteAllFrom("s_system.resource_history"))));
    }

    @Test
    public void findResourceHistory() {

        // Given
        Tenant tenant = getTenant();
        User user1 = new User();
        user1.setId("user1");
        User user2 = new User();
        user2.setId("user2");

        this.resourceHistoryRepositoryAdapter.addHistoryForUser(tenant, getResourceHistory("id1", "job", "1"), user1).block();
        this.resourceHistoryRepositoryAdapter.addHistoryForUser(tenant, getResourceHistory("id2", "job", "1"), user1).block();
        this.resourceHistoryRepositoryAdapter.addHistoryForUser(tenant, getResourceHistory("id3", "job", "2"), user1).block();
        this.resourceHistoryRepositoryAdapter.addHistoryForUser(tenant, getResourceHistory("id4", "job", "3"), user1).block();
        this.resourceHistoryRepositoryAdapter.addHistoryForUser(tenant, getResourceHistory("id5", "job", "4"), user1).block();
        this.resourceHistoryRepositoryAdapter.addHistoryForUser(tenant, getResourceHistory("id6", "job", "5"), user1).block();
        this.resourceHistoryRepositoryAdapter.addHistoryForUser(tenant, getResourceHistory("id7", "job", "6"), user1).block();
        this.resourceHistoryRepositoryAdapter.addHistoryForUser(tenant, getResourceHistory("id8", "job", "6"), user1).block();
        this.resourceHistoryRepositoryAdapter.addHistoryForUser(tenant, getResourceHistory("id9", "job", "7"), user1).block();

        this.resourceHistoryRepositoryAdapter.addHistoryForUser(tenant, getResourceHistory("id10", "job", "1"), user2).block();

        // When
        List<ResourceHistory> resultsUser1 = this.resourceHistoryRepositoryAdapter.findHistoryForUser(tenant, user1).collectList().block();
        List<ResourceHistory> resultsUser2 = this.resourceHistoryRepositoryAdapter.findHistoryForUser(tenant, user2).collectList().block();

        // Then
        assertThat(resultsUser2)
                .hasSize(1)
                .usingRecursiveFieldByFieldElementComparatorIgnoringFields("created")
                .containsExactly(
                        getResourceHistory("id10", "job", "1")
                );
        // Une ressource revue n'est pas doublée, la plus récente d'abord ; la purge garde les 10 plus
        // récentes (requête identique au legacy) : 7 ressources distinctes ici. L'attente « 5 » du
        // legacy ne correspondait à aucun code — le test ne tournait jamais (dette 2).
        assertThat(resultsUser1)
                .extracting(ResourceHistory::getResourceId)
                .containsExactly("7", "6", "5", "4", "3", "2", "1");

    }

    private ResourceHistory getResourceHistory(String id, String resourceType, String resourceId) {
        ResourceHistory history = new ResourceHistory();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        history.setCreated(now);
        history.setId(id);
        history.setResourceType(resourceType);
        history.setResourceId(resourceId);
        return history;
    }

    private Tenant getTenant() {
        Tenant tenant = new Tenant();
        tenant.setId("platform-demo-azure");
        return tenant;
    }
}
