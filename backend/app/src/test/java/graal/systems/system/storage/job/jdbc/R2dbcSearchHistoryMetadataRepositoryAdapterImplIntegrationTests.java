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
import graal.systems.system.SearchHistory;
import graal.systems.system.adapter.SearchHistoryRepositoryAdapter;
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
public class R2dbcSearchHistoryMetadataRepositoryAdapterImplIntegrationTests {

    private static DbSetupTracker TRACKER = new DbSetupTracker();

    @Autowired
    private Destination destination;

    @Autowired
    private SearchHistoryRepositoryAdapter resourceHistoryRepositoryAdapter;

    @BeforeEach
    public void init() {
        TRACKER.launchIfNecessary(new DbSetup(this.destination, CompositeOperation.sequenceOf(deleteAllFrom("s_system.search_history"))));
    }

    @Test
    public void findSearchHistory() {

        // Given
        Tenant tenant = getTenant();
        User user1 = new User();
        user1.setId("user1");
        User user2 = new User();
        user2.setId("user2");

        this.resourceHistoryRepositoryAdapter.addHistoryForUser(tenant, getSearchHistory("id1", "job1"), user1).block();
        this.resourceHistoryRepositoryAdapter.addHistoryForUser(tenant, getSearchHistory("id2", "job2"), user1).block();
        this.resourceHistoryRepositoryAdapter.addHistoryForUser(tenant, getSearchHistory("id3", "job3"), user1).block();
        this.resourceHistoryRepositoryAdapter.addHistoryForUser(tenant, getSearchHistory("id4", "job4"), user1).block();
        this.resourceHistoryRepositoryAdapter.addHistoryForUser(tenant, getSearchHistory("id5", "job4"), user1).block();
        this.resourceHistoryRepositoryAdapter.addHistoryForUser(tenant, getSearchHistory("id6", "job5"), user1).block();
        this.resourceHistoryRepositoryAdapter.addHistoryForUser(tenant, getSearchHistory("id7", "job6"), user1).block();
        this.resourceHistoryRepositoryAdapter.addHistoryForUser(tenant, getSearchHistory("id8", "job7"), user1).block();
        this.resourceHistoryRepositoryAdapter.addHistoryForUser(tenant, getSearchHistory("id9", "job7"), user1).block();

        this.resourceHistoryRepositoryAdapter.addHistoryForUser(tenant, getSearchHistory("id10", "job"), user2).block();

        // When
        List<SearchHistory> resultsUser1 = this.resourceHistoryRepositoryAdapter.findHistoryForUser(tenant, user1).collectList().block();
        List<SearchHistory> resultsUser2 = this.resourceHistoryRepositoryAdapter.findHistoryForUser(tenant, user2).collectList().block();

        // Then
        assertThat(resultsUser2)
                .hasSize(1)
                .usingRecursiveFieldByFieldElementComparatorIgnoringFields("created")
                .containsExactly(
                        getSearchHistory("id10", "job")
                );
        assertThat(resultsUser1)
                .hasSize(5)
                .usingRecursiveFieldByFieldElementComparatorIgnoringFields("created")
                .containsExactly(
                        getSearchHistory("id8", "job7"),
                        getSearchHistory("id7", "job6"),
                        getSearchHistory("id6", "job5"),
                        getSearchHistory("id4", "job4"),
                        getSearchHistory("id3", "job3")
                );
    }

    private SearchHistory getSearchHistory(String id, String term) {
        SearchHistory history = new SearchHistory();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        history.setCreated(now);
        history.setId(id);
        history.setTerm(term);
        return history;
    }

    private Tenant getTenant() {
        Tenant tenant = new Tenant();
        tenant.setId("platform-demo-azure");
        return tenant;
    }
}
