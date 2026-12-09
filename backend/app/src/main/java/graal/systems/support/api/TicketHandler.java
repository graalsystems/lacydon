package graal.systems.support.api;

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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.github.fge.jsonpatch.JsonPatch;
import graal.systems.rest.JsonUtils;
import graal.systems.support.Action;
import graal.systems.support.SubscriptionTicketSecrets;
import graal.systems.support.StandardErrorCodes;
import graal.systems.support.Ticket;
import graal.systems.support.port.ActionManagerInputPort;
import graal.systems.support.port.ChallengeManagerInputPort;
import graal.systems.support.port.TicketManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Optional;

import static graal.systems.support.api.Constants.DATA_ERROR;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class TicketHandler {

    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final TicketManagerInputPort ticketManagerInputPort;
    private final ChallengeManagerInputPort challengeManagerInputPort;
    private final ActionManagerInputPort actionManagerInputPort;
    /** L'inscription sur invitation (D9, 2026-11-15). */
    private final graal.systems.support.port.SignupGateInputPort signupGate;
    private final ObjectMapper objectMapper;

    public Mono<ServerResponse> findTicketByTicketId(ServerRequest request) {
        String ticketId = request.pathVariable("ticket_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.ticketManagerInputPort.findTicketByTicketId(tenant, ticketId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_TICKET)
                                        .bodyValue(SubscriptionTicketSecrets.forApi(m)))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.TICKET_NOT_FOUND.getError(ticketId))
                                ));
    }

    /**
     * L'adresse de l'appelant transmise au vérificateur du défi : {@code X-Real-IP}, que NGINX écrase avec
     * l'adresse réelle (règle 10, SEC-8, 2026-10-06). Avant : {@code X-Forwarded-For[0]}, fourni par
     * l'appelant, et à défaut l'adresse de connexion, que le {@code ForwardedHeaderTransformer} réécrit
     * depuis ce même en-tête. Sans {@code X-Real-IP} : {@code null}, le paramètre {@code remoteip} est omis.
     */
    protected static String getRootClientIP(ServerRequest request) {
        return StringUtils.trimToNull(request.headers().firstHeader("X-Real-IP"));
    }

    private static final java.util.regex.Pattern IP_LITERAL = java.util.regex.Pattern.compile("^[0-9A-Fa-f:.]{2,45}$");

    /**
     * La preuve de consentement d'un mandat SEPA déclaré à l'inscription, comme {@code PaymentMethodHandler}
     * de billing : {@code X-Real-IP} s'il a la forme d'une adresse (règle 10), et le navigateur.
     */
    static graal.systems.support.SignatureEvidence evidence(ServerRequest request) {
        String ip = getRootClientIP(request);
        if (ip != null && !IP_LITERAL.matcher(ip).matches()) {
            ip = null;
        }
        return new graal.systems.support.SignatureEvidence(ip, request.headers().firstHeader(org.springframework.http.HttpHeaders.USER_AGENT));
    }

    /**
     * {@code GET /tickets/challenge} (SEC-8, 2026-10-06) : un défi ALTCHA neuf, public comme
     * {@code POST /tickets}. Rendu en {@code application/json} (le widget le lit sans en-tête
     * {@code Accept}), jamais mis en cache.
     */
    public Mono<ServerResponse> challenge(ServerRequest request) {
        return this.challengeManagerInputPort.createChallenge()
                .flatMap(c -> ServerResponse.ok()
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .header("Cache-Control", "no-store")
                        .bodyValue(c));
    }

    public Mono<ServerResponse> create(ServerRequest request) {

        Mono<Boolean> validChallenge = Mono.just(false);
        Optional<String> challenge = request.queryParam("challenge");
        if (challenge.isPresent()) {
            String value = challenge.get();
            validChallenge = this.challengeManagerInputPort.processResponse(value, getRootClientIP(request));
        }

        return validChallenge
                .flatMap(res -> this.tenantWebArgumentResolver.getOptionalTenant(request)
                        .flatMap(tenant ->
                                {
                                    Mono<Ticket> ticketMono = request.bodyToMono(Ticket.class);
                                    return ticketMono
                                            // D9 : une demande d'abonnement exige une invitation (ou l'administrateur de la plateforme)
                                            .flatMap(ticket -> this.signupGate.admit(ticket, request.queryParam("invitation").orElse(null)).thenReturn(ticket))
                                            .flatMap(ticket -> this.ticketManagerInputPort.createTicket(tenant, ticket, res, evidence(request)))
                                            .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                                    .contentType(Constants.DATA_TICKET)
                                                    .bodyValue(SubscriptionTicketSecrets.forApi(m)));
                                }
                        ));
    }

    public Mono<ServerResponse> findTickets(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.ticketManagerInputPort.findTickets(tenant)
                                .map(SubscriptionTicketSecrets::forApi)
                                .collectList()
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_TICKET)
                                        .bodyValue(m))
                );
    }

    public Mono<ServerResponse> deleteTicketByTicketId(ServerRequest request) {
        String ticketId = request.pathVariable("ticket_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.ticketManagerInputPort.deleteTicketByTicketId(tenant, ticketId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.TICKET_NOT_FOUND.getError(ticketId))
                                )
                );
    }

    private Ticket applyPatchToTicket(JsonPatch patch, Ticket targetTicket) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetTicket, Ticket.class);
    }

    public Mono<ServerResponse> updateTicket(ServerRequest request) {
        String ticketId = request.pathVariable("ticket_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.ticketManagerInputPort.findTicketByTicketId(tenant, ticketId)
                                .flatMap(ticket ->
                                        request.bodyToMono(JsonNode.class)
                                                .map(JsonUtils::toJsonPatch)
                                                .flatMap(p ->
                                                        this.ticketManagerInputPort.updateTicket(tenant, ticket, applyPatchToTicket(p, ticket))
                                                                .flatMap(e -> ServerResponse.ok()
                                                                        .contentType(Constants.DATA_TICKET)
                                                                        .bodyValue(SubscriptionTicketSecrets.forApi(e)))))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.TICKET_NOT_FOUND.getError(ticketId))
                                )
                );
    }

    /**
     * {@code POST /signup-invitations} (D9, 2026-11-15) : l'administrateur de la plateforme invite une adresse à
     * s'inscrire. Corps {@code {"email": "...", "validityHours": 168}} ; rend le jeton, à transmettre à l'invité
     * (paramètre {@code invitation} de {@code POST /tickets}).
     */
    public Mono<ServerResponse> invite(ServerRequest request) {
        return request.bodyToMono(JsonNode.class)
                .flatMap(body -> {
                    String email = body.path("email").asString("");
                    long hours = body.path("validityHours").asLong(0);
                    return this.signupGate.invite(email, hours > 0 ? java.time.Duration.ofHours(hours) : null);
                })
                .flatMap(i -> ServerResponse.status(HttpStatus.CREATED)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .header("Cache-Control", "no-store")
                        .bodyValue(java.util.Map.of("token", i.token(), "email", i.email(), "expiresAt", i.expiresAt().toString())));
    }

    public Mono<ServerResponse> execute(ServerRequest request) {
        String ticketId = request.pathVariable("ticket_id");
        // D9 : créer le locataire d'un abonnement est un geste de l'éditeur (administrateur de la plateforme).
        return this.signupGate.requireOperator().then(Mono.defer(() -> this.tenantWebArgumentResolver.getTenant(request)))
                .flatMap(tenant ->
                                this.ticketManagerInputPort.findTicketByTicketId(tenant, ticketId)
                                        .flatMap(ticket ->
                                                        request.bodyToMono(Action.class)
                                                                .flatMap(action -> this.actionManagerInputPort.execute(ticket, action))
                                                                .then(ServerResponse
                                                                        .status(HttpStatus.CREATED)
                                                                        .build())
//                                                .onErrorResume(ex -> ServerResponse.badRequest().build())
                                        )
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                .contentType(DATA_ERROR)
                                                .bodyValue(StandardErrorCodes.TICKET_NOT_FOUND.getError(ticketId))
                                        )
                );
    }
}
