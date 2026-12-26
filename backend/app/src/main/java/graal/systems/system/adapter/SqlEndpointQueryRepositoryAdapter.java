package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;

/**
 * The statements running through the SQL endpoint (ADR 0139): whose they are, so that their pages are served to their
 * owner only, by any replica, and so that they can be counted and cancelled. Never the text of a statement.
 */
public interface SqlEndpointQueryRepositoryAdapter {

    /**
     * @param reservation the key of the row, chosen before the engine has named the query
     * @param queryId     what the engine calls it; {@code null} until it has answered
     * @param nextPath    the path of the next page on the engine, to cancel a query nobody reads any more
     */
    record Running(String reservation, String tenantId, String userId, String warehouseId, String queryId, String nextPath,
                   Instant started, Instant seen) {
    }

    /**
     * Writes the row unless the person or the organization already has its maximum of running statements. Atomic across
     * replicas. A statement is running when it is not finished and was seen after {@code alive}.
     */
    Mono<Boolean> reserve(Running running, Instant alive, int perUser, int perOrganization);

    /** The engine has named the query. */
    Mono<Void> started(String reservation, String queryId, String nextPath);

    /** A page was asked or answered; {@code nextPath} {@code null}: the query is over. */
    Mono<Void> seen(String reservation, String nextPath, Instant now);

    /** Over, with no page left to serve. {@code true} for the call that ended it, {@code false} if it already was. */
    Mono<Boolean> finished(String reservation, Instant now);

    /** Over because its last page is being answered: {@code lastPage} may be asked again for a while. As {@link #finished}. */
    Mono<Boolean> answeredLast(String reservation, String lastPage, Instant now);

    /**
     * The query of this person in this organization while it runs; once it is over, only for its {@code lastPage}, if
     * it was answered after {@code since}. Empty otherwise, and for anybody else.
     */
    Mono<Running> find(String tenantId, String userId, String queryId, String lastPage, Instant since);

    /**
     * Those nobody reads any more ({@code seen} before {@code idle}) or that started before {@code tooOld}, marked
     * finished by this call: each is given to one replica only.
     */
    Flux<Running> expire(Instant idle, Instant tooOld, Instant now);

    /** Forgets what finished before. */
    Mono<Void> purge(Instant before);
}
