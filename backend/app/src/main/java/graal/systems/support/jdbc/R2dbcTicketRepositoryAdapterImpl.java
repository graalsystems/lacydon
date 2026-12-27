package graal.systems.support.jdbc;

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

import graal.systems.core.NothingWrittenException;
import graal.systems.support.StandardErrorCodes;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import graal.systems.core.SharedConstants;
import graal.systems.core.Tenant;
import graal.systems.core.json.JsonUtils;
import graal.systems.support.Ticket;
import graal.systems.support.TicketStatus;
import graal.systems.support.adapter.TicketRepositoryAdapter;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcTicketRepositoryAdapterImpl implements TicketRepositoryAdapter {

    private final DatabaseClient databaseClient;

    public final BiFunction<Row, RowMetadata, Ticket> ticketMapper = (row, meta) -> {
        Ticket ticket = new Ticket();
        ticket.setId(row.get("id", String.class));
        ticket.setTenantId(row.get("tenant_id", String.class));
        ticket.setStatus(TicketStatus.valueOf(row.get("status", String.class).toUpperCase(Locale.ROOT)));
        ticket.setTitle(row.get("title", String.class));
        ticket.setDescription(row.get("description", String.class));
        ticket.setCreated(row.get("created", Instant.class));
        ticket.setUpdated(row.get("updated", Instant.class));
        ticket.setDetails(JsonUtils.parseJson(getObjectMapper(), row.get("details", String.class), new TypeReference<>() {
        }));
        return ticket;
    };

    @Getter
    private final ObjectMapper objectMapper;

    @Transactional(readOnly = false)
    @Override
    public Mono<Ticket> createTicket(Optional<Tenant> tenant, Ticket ticket) {
        log.info("Storing new ticket {}", ticket.getId());
        return this.databaseClient
                .sql("""
                        insert into s_support.ticket (
                            id,
                            tenant_id,
                            title,
                            status,
                            description,
                            details,
                            created,
                            updated
                        ) values (
                            :id,
                            :tenant_id,
                            :title,
                            :status,
                            :description,
                            :details,
                            :created, 
                            :updated
                        )
                        """)
                .bind("id", ticket.getId())
                .bind("tenant_id", tenant.map(Tenant::getId).orElse(SharedConstants.ADMIN_TENANT)) // Tenant id for "classic" ticket, or linked to admin tenant
                .bind("title", fromOrEmpty(ticket.getTitle(), String.class))
                .bind("status", fromOrEmpty(ticket.getStatus().name(), String.class))
                .bind("description", fromOrEmpty(ticket.getDescription(), String.class))
                .bind("details", fromOrEmpty(JsonUtils.toJson(this.objectMapper, ticket.getDetails(), new TypeReference<>() {
                }), String.class))
                .bind("created", ticket.getCreated())
                .bind("updated", ticket.getUpdated())
                .then()
                .thenReturn(ticket);
    }

    @Override
    public Mono<Ticket> updateTicket(Tenant tenant, Ticket ticket) {
        return this.databaseClient
                .sql("""
                        update s_support.ticket set 
                        title = :title,
                        description = :description, 
                        details = :details, 
                        updated = :updated,
                        status = :status
                        where id = :id and tenant_id = :tenant_id
                        """)
                .bind("title", ticket.getTitle())
                .bind("description", fromOrEmpty(ticket.getDescription(), String.class))
                .bind("details", fromOrEmpty(JsonUtils.toJson(this.objectMapper, ticket.getDetails(), new TypeReference<>() {
                }), String.class))
                .bind("updated", ticket.getUpdated())
                .bind("status", fromOrEmpty(ticket.getStatus().name(), String.class))
                .bind("id", ticket.getId())
                .bind("tenant_id", tenant.getId())
                .fetch().rowsUpdated()
                // Debt 29: zero rows written = the resource is no longer there (or out of scope) → 404, not 200.
                .flatMap(NothingWrittenException.atLeastOne(ticket, () -> StandardErrorCodes.TICKET_NOT_FOUND.getError(ticket.getId())))
                ;
    }

    @Override
    public Mono<Acceptance> findAcceptance(Ticket ticket) {
        return this.databaseClient
                .sql("select accepting_since, organization_id from s_support.ticket where id = :id and tenant_id = :tenant_id")
                .bind("id", ticket.getId())
                .bind("tenant_id", ticket.getTenantId())
                .map((row, meta) -> new Acceptance(row.get("accepting_since", Instant.class), row.get("organization_id", String.class)))
                .one();
    }

    @Override
    public Mono<Boolean> claimAcceptance(Ticket ticket, String previousOrganizationId, String organizationId, Instant now,
                                         Instant abandonedBefore) {
        String sql = """
                update s_support.ticket set accepting_since = :now, organization_id = :organization_id
                where id = :id and tenant_id = :tenant_id and status = :status
                and (accepting_since is null or accepting_since < :abandoned_before)
                """ + (previousOrganizationId == null ? "and organization_id is null" : "and organization_id = :previous");
        DatabaseClient.GenericExecuteSpec spec = this.databaseClient
                .sql(sql)
                .bind("now", now)
                .bind("organization_id", organizationId)
                .bind("id", ticket.getId())
                .bind("tenant_id", ticket.getTenantId())
                .bind("status", TicketStatus.OPEN.name())
                .bind("abandoned_before", abandonedBefore);
        if (previousOrganizationId != null) {
            spec = spec.bind("previous", previousOrganizationId);
        }
        return spec.fetch().rowsUpdated().map(rows -> rows > 0);
    }

    @Override
    public Mono<Void> releaseAcceptance(Ticket ticket, String organizationId) {
        return this.databaseClient
                .sql("update s_support.ticket set accepting_since = null where id = :id and organization_id = :organization_id")
                .bind("id", ticket.getId())
                .bind("organization_id", organizationId)
                .then();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Ticket> findTickets(Tenant tenant) {
        String sql = "select * from s_support.ticket where tenant_id = :tenant_id order by created desc";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .map(this.ticketMapper)
                .all();
    }

    @Override
    public Flux<Ticket> findAllTickets() {
        String sql = "select * from s_support.ticket order by created desc";
        return this.databaseClient
                .sql(sql)
                .map(this.ticketMapper)
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Ticket> findTicketById(Tenant tenant, String ticketId) {
        return this.databaseClient
                .sql("select * from s_support.ticket where tenant_id = :tenant_id and id = :ticket_id")
                .bind("tenant_id", tenant.getId())
                .bind("ticket_id", ticketId)
                .map(this.ticketMapper)
                .one();
    }

    @Transactional(readOnly = false)
    @Override
    public Mono<Void> deleteTicketById(Tenant tenant, String ticketId) {
        return this.databaseClient
                .sql("delete from s_support.ticket where tenant_id = :tenant_id and id = :ticket_id")
                .bind("tenant_id", tenant.getId())
                .bind("ticket_id", ticketId)
                .fetch().rowsUpdated()
                // Debt 29: zero rows deleted = nothing happened → 404, not 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.TICKET_NOT_FOUND.getError(ticketId)));
    }
}
