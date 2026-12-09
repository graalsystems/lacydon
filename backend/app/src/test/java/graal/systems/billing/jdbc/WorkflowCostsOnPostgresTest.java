package graal.systems.billing.jdbc;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.UsageForTypeAndReference;
import graal.systems.core.ProductType;
import graal.systems.core.Tenant;
import graal.systems.core.Usage;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code GET /costs?for=workflow|workflowrun} sur un VRAI PostgreSQL (changelog {@code s_billing}) : le filtre
 * est une inclusion JSON ({@code dimensions @> …}), sans jointure vers les runs. L'usage d'un run d'étape
 * doit donc PORTER {@code workflow_id} et {@code workflow_run_id} (2026-10-26) ; avant, il ne portait que
 * {@code project_id}, {@code job_id}, {@code run_id} et les deux vues restaient à zéro.
 */
class WorkflowCostsOnPostgresTest {

    static final Instant T0 = Instant.parse("2026-10-26T10:00:00Z");

    static ReplicaTestDatabase db;
    static R2DbcUsageRepositoryAdapterImpl usages;

    @BeforeAll
    static void base() throws Exception {
        db = ReplicaTestDatabase.create("workflow_costs");
        db.migrate("s_billing", "classpath:/db/changelog/db.changelog-billing-master.xml");
        usages = new R2DbcUsageRepositoryAdapterImpl(db.newDatabaseClient(), tools.jackson.databind.json.JsonMapper.builder().build());
    }

    static Usage usage(Map<String, String> dimensions, long minutes) {
        Usage usage = new Usage();
        usage.setCreated(T0);
        usage.setQuantity(minutes);
        usage.setProductType(ProductType.INSTANCE);
        usage.setProductReference("small");
        usage.setDimensions(dimensions);
        return usage;
    }

    static BigDecimal total(Tenant tenant, Map<String, String> dimensions) {
        List<UsageForTypeAndReference> found = usages.getUsageFor(tenant, dimensions, T0.minusSeconds(3600), T0.plusSeconds(3600)).block();
        return found.stream().map(UsageForTypeAndReference::getTotal).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    @Test
    @DisplayName("l'usage d'un run d'étape se retrouve par workflow et par run de workflow ; un run hors workflow n'y entre pas")
    void stepRunUsageIsFoundByWorkflowAndWorkflowRun() {
        Tenant tenant = new Tenant();
        tenant.setId("wf-t");
        // Les dimensions qu'écrit RunUsage pour le run de job « jr-1 » de l'étape du run de workflow « wr-1 ».
        usages.createUsage(tenant, usage(Map.of("project_id", "p", "job_id", "j", "run_id", "jr-1",
                "workflow_id", "wf-1", "workflow_run_id", "wr-1", "instances", "1"), 20)).block();
        usages.createUsage(tenant, usage(Map.of("project_id", "p", "job_id", "j", "run_id", "jr-2",
                "workflow_id", "wf-1", "workflow_run_id", "wr-2", "instances", "1"), 7)).block();
        usages.createUsage(tenant, usage(Map.of("project_id", "p", "job_id", "j", "run_id", "jr-3", "instances", "1"), 100)).block();

        assertThat(total(tenant, Map.of("workflow_id", "wf-1"))).isEqualByComparingTo("27");
        // Le filtre de CostManager.getCostsForWorkflowRun.
        assertThat(total(tenant, Map.of("workflow_id", "wf-1", "workflow_run_id", "wr-1"))).isEqualByComparingTo("20");
        assertThat(total(tenant, Map.of("workflow_id", "wf-1", "run_id", "wr-1")))
                .as("l'ancien filtre (run_id = run de WORKFLOW) : jamais rien, run_id est celui du run de job").isEqualByComparingTo("0");
    }
}
