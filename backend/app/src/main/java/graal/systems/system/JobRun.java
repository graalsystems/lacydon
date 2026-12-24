package graal.systems.system;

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

import graal.systems.core.Metadata;
import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.domain.Persistable;

import java.io.Serializable;
import java.time.Instant;
import java.util.List;

/**
 * An instance of a run.
 */
@Data
public class JobRun implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;

    private String jobId;

    private String projectId;

    private String infrastructureId;

    private String deviceId;
    /**
     * The run name.
     */
    private String name;
    /**
     * A description.
     */
    private String description;

    private String owner;
//
    private boolean isContinuous;
    /**
     * Represent the instant of the creation of this run: variables resolution, check configuration, prepare token and secret
     */
    private Instant created;
    /**
     * Represent the instant when the run has been updated.
     */
    private Instant updated;
    /**
     * The moment the run ACTUALLY started ({@code started} event: main container launched,
     * SQL query sent, device run under way), column {@code s_system.run.started_at} (2026-10-26).
     * It is the start of the BILLED duration: queueing, image pull and Pending are
     * not part of it. Null as long as the run has not started. Written by {@code EventManager} only; outside
     * the API JSON ({@code @JsonIgnore}): neither read nor modifiable by a PATCH of the run.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private Instant startedAt;
    /**
     * The current status of the run.
     * Can not be null.
     */
    private String status;
    /**
     * A raw bucket containing all the specific properties of the run.
     */
    private Metadata metadata;

    private List<String> parameters;

    /**
     * The instance type chosen AT LAUNCH (lot L05, F4.2): optional, it replaces the job's
     * and those of its members for THIS run (pod limits, quotas, usage). Written with the run, never
     * modified afterwards.
     */
    private String instanceType;

    /**
     * The EXTERNAL reference set at launch by the caller (identifier of their request, of a work item…):
     * free, bounded to {@link ExternalRefs#MAX_LENGTH} characters, never interpreted or modified afterwards (column
     * {@code s_system.run.external_ref}, no UPDATE writes it). Returned with the run, filterable, and written
     * into the
     * audit line of the creation. {@code NON_EMPTY}: absent from the JSON of a run that carries none (ADR 0014).
     */
    private String externalRef;

    /**
     * The delivery of the command to the device (ADR 0085, lot E4): present ONLY for a run on a
     * device in {@code agent} mode, read from {@code s_system.device_message}. Never written by the API.
     */
    @Transient
    private RunDelivery delivery;

    @Transient
    public boolean isNew() {
        return true;
    }
}
