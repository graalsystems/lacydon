package graal.systems.core.json;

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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonView;
import graal.systems.core.Metadata;
import graal.systems.core.Views;

import java.time.Instant;

@JsonView(Views.Public.class)
public abstract class IdentityMixin {

    @JsonView(Views.Internal.class)
    @JsonProperty("remote_identity_id")
    private String remoteIdentityId;

    /**
     * The secret of the identity's Keycloak client — that is, the password of an MCP agent.
     *
     * <p>Workstream 11 (ADR 0015): it came out for ANY reader of {@code GET /identities/{id}},
     * including an ordinary user of the tenant. {@code Internal} view only: creation
     * reveals it once ({@code IdentityHandler#createIdentity} sets the {@code Internal}
     * hint whatever the caller), administrators and the scheduler's internal
     * calls read it back, nobody else.</p>
     *
     * <p><strong>This annotation must live HERE and nowhere else.</strong> The nine modules
     * each call {@code SharedJacksonConfigurer.configure(builder)} before adding their
     * own mixins: a second {@code addMixIn(Identity.class, …)} in a module is overwritten
     * as soon as another module calls this configurator again — the order of the
     * {@code JsonMapperBuilderCustomizer}s is not guaranteed. Measured on 2026-09-26: the same
     * annotation placed in {@code iam/api} was true in a unit test and FALSE in
     * the application (the secret came out in the Public view).</p>
     */
    @JsonView(Views.Internal.class)
    private String secret;

    @JsonProperty("tenant_id")
    private String tenantId;

    private Instant updated;
    @JsonView(Views.Internal.class)

    private Metadata metadata;
    @JsonIgnore
    abstract boolean isNew();

}
