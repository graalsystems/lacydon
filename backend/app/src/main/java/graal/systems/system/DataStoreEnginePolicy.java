package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

import java.io.Serializable;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * The policy of a managed store engine (ADR 0120 §3, decision D4): the PLATFORM administrator bounds each
 * engine (enabled, min / max / default replicas, max copies, admitted editions), by default ({@code
 * tenant_id} absent) or
 * for a tenant; the user chooses within these bounds. Table {@code s_system.datastore_engine_policy}, read
 * tenant first, then default.
 *
 * <p>Neo4j Enterprise (BYOL): {@code licence_reference} set by the administrator for ONE tenant; graal
 * records who
 * attested it and when ({@code licence_attested_by}, {@code licence_attested_at}). An attestation, not a
 * technical verification of the license.</p>
 *
 * <p>On read ({@code GET /datastore-engines}), the server adds {@code family}, {@code scope} ({@code default} or
 * {@code tenant}), {@code capability} and {@code available} / {@code unavailable_reason}.</p>
 */
@Data
public class DataStoreEnginePolicy implements Serializable {
    private String engine;
    private String tenantId;
    private Boolean enabled;
    private Integer minReplicas;
    private Integer maxReplicas;
    private Integer defaultReplicas;
    private Integer maxCopies;
    private List<String> editions = new ArrayList<>();
    private String licenceReference;
    private String licenceAttestedBy;
    private Instant licenceAttestedAt;
    private Instant updated;

    // --- set by the server, on read ---------------------------------------------------------
    private String family;
    private String scope;
    private Capability capability;
    private Boolean available;
    private String unavailableReason;

    /** What the ENGINE can do, whatever the policy (code constants). */
    @Data
    public static class Capability implements Serializable {
        private int maxReplicas;
        private List<Integer> forbiddenReplicas = new ArrayList<>();
        private boolean copies;
        private int maxCopies;
        private List<String> editions = new ArrayList<>();
        private boolean scaleDown;
    }

    public boolean licenceAttested() {
        return this.licenceReference != null && !this.licenceReference.isBlank() && this.licenceAttestedAt != null;
    }
}
