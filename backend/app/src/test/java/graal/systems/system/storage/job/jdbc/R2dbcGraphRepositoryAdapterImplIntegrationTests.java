package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.ninja_squad.dbsetup.DbSetup;
import com.ninja_squad.dbsetup.destination.Destination;
import graal.systems.core.Tenant;
import graal.systems.system.Graph;
import graal.systems.system.adapter.GraphRepositoryAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static com.ninja_squad.dbsetup.Operations.deleteAllFrom;
import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("jdbc-job-test")
@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(classes = RepositoryTestConfiguration.class)
public class R2dbcGraphRepositoryAdapterImplIntegrationTests {

    @Autowired
    private Destination destination;
    @Autowired
    private GraphRepositoryAdapter graphs;

    private final Tenant tenant = new Tenant();

    @BeforeEach
    public void init() {
        new DbSetup(this.destination, deleteAllFrom("s_system.graph")).launch();
        this.tenant.setId("graph-order");
    }

    /** PostgreSQL moves an updated row: without an order, a saved graph went to another page. */
    @Test
    @DisplayName("newest first, and saving a graph does not move it to another page")
    public void findGraphs_order() {
        Graph oldest = create("g1", 1);
        create("g2", 2);
        create("g3", 3);
        oldest.setDescription("saved again");
        this.graphs.updateGraph(this.tenant, oldest).block();
        Graph newest = create("g4", 4);
        newest.setDescription("saved again");
        this.graphs.updateGraph(this.tenant, newest).block();

        assertThat(page(0)).containsExactly("g4", "g3");
        assertThat(page(1)).containsExactly("g2", "g1");
    }

    private List<String> page(int number) {
        return this.graphs.findGraphs(this.tenant, PageRequest.of(number, 2), Optional.empty(), Optional.empty()).block()
                .map(Graph::getId).getContent();
    }

    private Graph create(String id, int day) {
        Graph graph = new Graph();
        graph.setId(id);
        graph.setName(id);
        graph.setOwner("owner");
        graph.setType("job");
        graph.setCreated(Instant.parse("2026-01-0" + day + "T00:00:00Z"));
        graph.setUpdated(graph.getCreated());
        return this.graphs.createGraph(this.tenant, graph).block();
    }
}
