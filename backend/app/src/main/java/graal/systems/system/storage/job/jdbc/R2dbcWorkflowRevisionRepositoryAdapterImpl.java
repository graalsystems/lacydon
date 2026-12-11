// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.storage.job.jdbc;

import graal.systems.core.Tenant;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRevision;
import graal.systems.system.adapter.WorkflowRevisionRepositoryAdapter;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/**
 * {@code s_system.workflow_revision} (ADR 0102 §6) : the definition of a workflow at each save that changed it, in the
 * JSON of the contract (the application's mapper), without its internal metadata.
 */
@Service
public class R2dbcWorkflowRevisionRepositoryAdapterImpl implements WorkflowRevisionRepositoryAdapter {

    private final DatabaseClient databaseClient;
    private final ObjectMapper objectMapper;

    public R2dbcWorkflowRevisionRepositoryAdapterImpl(DatabaseClient databaseClient, ObjectMapper objectMapper) {
        this.databaseClient = databaseClient;
        this.objectMapper = objectMapper;
    }

    /** What a revision keeps : the definition, never the identity of the row nor its internal metadata. */
    static Workflow definition(Workflow workflow) {
        Workflow copy = new Workflow();
        copy.setName(workflow.getName());
        copy.setDescription(workflow.getDescription());
        copy.setTasks(workflow.getTasks());
        copy.setSchedule(workflow.getSchedule());
        copy.setParameters(workflow.getParameters());
        copy.setLabels(workflow.getLabels());
        copy.setNotifications(workflow.getNotifications());
        copy.setSla(workflow.getSla());
        copy.setMaxActiveRuns(workflow.getMaxActiveRuns());
        copy.setMaxParallelTasks(workflow.getMaxParallelTasks());
        copy.setFailurePolicy(workflow.getFailurePolicy());
        copy.setInputs(workflow.getInputs());
        copy.setMetadata(null);
        return copy;
    }

    @Override
    public Mono<Void> record(Tenant tenant, Workflow workflow, String author, Instant now) {
        String json = this.objectMapper.writeValueAsString(definition(workflow));
        // Un numéro de plus que la dernière révision, et seulement si la définition a changé ; deux écritures
        // simultanées : la seconde ne s'écrit pas (clé primaire), la suivante la rattrape.
        return this.databaseClient.sql("""
                        insert into s_system.workflow_revision (workflow_id, tenant_id, revision, created, author, name, tasks_count, definition)
                        select :workflow_id, :tenant_id, coalesce(max(r.revision), 0) + 1, :created, :author, :name, :tasks_count, :definition
                        from s_system.workflow_revision r where r.workflow_id = :workflow_id
                        having coalesce((select l.definition from s_system.workflow_revision l where l.workflow_id = :workflow_id
                                         order by l.revision desc limit 1), '') <> :definition
                        on conflict (workflow_id, revision) do nothing
                        """)
                .bind("workflow_id", workflow.getId())
                .bind("tenant_id", tenant.getId())
                .bind("created", now.atOffset(ZoneOffset.UTC))
                .bind("author", fromOrEmpty(author, String.class))
                .bind("name", fromOrEmpty(workflow.getName(), String.class))
                .bind("tasks_count", workflow.getTasks() == null ? 0 : workflow.getTasks().size())
                .bind("definition", json)
                .then();
    }

    private WorkflowRevision revision(Row row, boolean withDefinition) {
        WorkflowRevision revision = new WorkflowRevision();
        revision.setWorkflowId(row.get("workflow_id", String.class));
        Integer number = row.get("revision", Integer.class);
        revision.setRevision(number == null ? 0 : number);
        OffsetDateTime created = row.get("created", OffsetDateTime.class);
        revision.setCreated(created == null ? null : created.toInstant());
        revision.setAuthor(row.get("author", String.class));
        revision.setName(row.get("name", String.class));
        revision.setTasksCount(row.get("tasks_count", Integer.class));
        if (withDefinition) {
            String json = row.get("definition", String.class);
            revision.setDefinition(json == null ? null : this.objectMapper.readValue(json, Workflow.class));
        }
        return revision;
    }

    @Override
    public Flux<WorkflowRevision> findRevisions(Tenant tenant, String workflowId) {
        return this.databaseClient.sql("select workflow_id, revision, created, author, name, tasks_count from s_system.workflow_revision"
                        + " where tenant_id = :tenant_id and workflow_id = :workflow_id order by revision desc")
                .bind("tenant_id", tenant.getId())
                .bind("workflow_id", workflowId)
                .map((row, meta) -> revision(row, false))
                .all();
    }

    @Override
    public Mono<WorkflowRevision> findRevision(Tenant tenant, String workflowId, int number) {
        return this.databaseClient.sql("select * from s_system.workflow_revision"
                        + " where tenant_id = :tenant_id and workflow_id = :workflow_id and revision = :revision")
                .bind("tenant_id", tenant.getId())
                .bind("workflow_id", workflowId)
                .bind("revision", number)
                .map((row, meta) -> revision(row, true))
                .one();
    }
}
