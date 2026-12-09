package graal.systems.system.yarn;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * L'état des applications YARN en mode réparti ({@code s_system.yarn_application_state}, ADR 0054, phase 2) :
 * une ligne par application, créée à la soumission (locataire, job et run fixés par graal-api), dont le pont
 * réécrit l'état (JSON opaque pour graal-api) et le relit après un redémarrage.
 */
public class YarnApplicationStates {

    /** Une ligne : à quel run l'application appartient, et l'état que le pont y a écrit (peut être null). */
    public record Row(String applicationId, String tenantId, String jobId, String runId, String state) {
    }

    private final DatabaseClient db;

    public YarnApplicationStates(DatabaseClient db) {
        this.db = db;
    }

    /** À la soumission : la ligne de l'application (idempotent ; un identifiant déjà pris n'est pas réattribué). */
    public Mono<Void> create(String applicationId, String tenantId, String jobId, String runId) {
        return this.db.sql("""
                        insert into s_system.yarn_application_state (application_id, tenant_id, job_id, run_id, state, updated)
                        values (:a, :t, :j, :r, null, :u) on conflict (application_id) do nothing""")
                .bind("a", applicationId).bind("t", tenantId).bind("j", jobId).bind("r", runId)
                .bind("u", OffsetDateTime.now(ZoneOffset.UTC))
                .fetch().rowsUpdated().then();
    }

    public Mono<Row> find(String applicationId) {
        return this.db.sql("select application_id, tenant_id, job_id, run_id, state from s_system.yarn_application_state "
                        + "where application_id = :a")
                .bind("a", applicationId)
                .map((row, meta) -> new Row(row.get("application_id", String.class), row.get("tenant_id", String.class),
                        row.get("job_id", String.class), row.get("run_id", String.class), row.get("state", String.class)))
                .one();
    }

    /** L'état écrit par le pont ; {@code false} si l'application n'a pas de ligne (jamais soumise par graal-api). */
    public Mono<Boolean> save(String applicationId, String state) {
        return this.db.sql("update s_system.yarn_application_state set state = :s, updated = :u where application_id = :a")
                .bind("s", state).bind("u", OffsetDateTime.now(ZoneOffset.UTC)).bind("a", applicationId)
                .fetch().rowsUpdated().map(n -> n > 0);
    }
}
