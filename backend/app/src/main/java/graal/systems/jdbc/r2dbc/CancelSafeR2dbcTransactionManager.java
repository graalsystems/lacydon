package graal.systems.jdbc.r2dbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.r2dbc.connection.ConnectionFactoryUtils;
import org.springframework.r2dbc.connection.ConnectionHolder;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.reactive.TransactionSynchronizationManager;
import reactor.core.publisher.Mono;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * An {@link R2dbcTransactionManager} whose transaction opening is not canceled halfway
 * (2026-10-15, `fix/connexion-transaction-avortee`).
 *
 * <h2>The defect</h2>
 * <p>A cancellation (Reactor {@code cancel} signal) arriving DURING {@code doBegin} — connection
 * taken from the pool, {@code BEGIN} sent, response not yet received — left a pool connection in
 * an open transaction:</p>
 * <ol>
 *   <li>{@code R2dbcTransactionManager#doBegin} (Spring 7.0.9) only handles the error
 *       ({@code onErrorResume} → return the connection), not the cancellation;</li>
 *   <li>the cancellation travels up to the acquisition of r2dbc-pool 1.0.2, whose
 *       {@code Operators.discardOnCancel(conn, () -> ref.release())} returns the RAW connection to the pool
 *       — without going through {@code PooledConnection#close}, hence without the {@code ROLLBACK} that the
 *       latter
 *       would have run — even AFTER having emitted it;</li>
 *   <li>the {@code BEGIN} (often {@code BEGIN READ ONLY}) still runs on the server side.</li>
 * </ol>
 * <p>The next borrower inherited the transaction: {@code Skipping begin transaction because status
 * is OPEN} in the driver, then "cannot execute INSERT in a read-only transaction", or, as soon as a
 * statement failed in it, {@code 25P02 current transaction is aborted} on the FIRST query of
 * every request served by that connection — as long as no transactional request ran a
 * {@code ROLLBACK} on it. Outside a transaction (auto-commit), the borrower's writes stayed in the
 * leaking transaction, never committed.</p>
 *
 * <p>Who cancels: any operator that stops at the first result or the first error —
 * {@code any}, {@code next}, {@code take}, {@code Mono.zip} on an error, the client disconnecting.
 * The measured case: {@code AbstractRbacService#hasAnyPermissions} ({@code flatMap(hasPermission).any(r -> r)})
 * cancels the permission reads still in progress ({@code @Transactional(readOnly = true)}) as soon as a
 * permission is found.</p>
 *
 * <h2>The fix</h2>
 * <p>The opening runs to completion, detached from downstream cancellation. If the downstream canceled in the
 * meantime,
 * the transaction opened for nothing is rolled back ({@code ROLLBACK}) and its connection returned CLEANLY
 * ({@code PooledConnection#close}). An opening error keeps Spring's handling (connection
 * returned). The rest — commit, rollback, cancellation AFTER opening
 * ({@code rollbackTransactionOnCancel}) — is unchanged.</p>
 */
@Slf4j
public class CancelSafeR2dbcTransactionManager extends R2dbcTransactionManager {

    private static final int PENDING = 0;
    private static final int DELIVERED = 1;
    private static final int CANCELLED = 2;

    public CancelSafeR2dbcTransactionManager(ConnectionFactory connectionFactory) {
        super(connectionFactory);
    }

    @Override
    protected Mono<Void> doBegin(TransactionSynchronizationManager synchronizationManager, Object transaction,
                                 TransactionDefinition definition) {
        Mono<Void> begin = super.doBegin(synchronizationManager, transaction, definition);
        return Mono.create(sink -> {
            ConnectionFactory connectionFactory = obtainConnectionFactory();
            Object before = synchronizationManager.getResource(connectionFactory);
            AtomicInteger state = new AtomicInteger(PENDING);
            sink.onCancel(() -> state.compareAndSet(PENDING, CANCELLED));
            begin.contextWrite(sink.contextView()).subscribe(
                    null,
                    error -> {
                        // Spring has already returned the connection (onErrorResume of doBegin).
                        if (state.compareAndSet(PENDING, DELIVERED)) {
                            sink.error(error);
                        }
                    },
                    () -> {
                        if (state.compareAndSet(PENDING, DELIVERED)) {
                            sink.success();
                        } else {
                            abandon(synchronizationManager, connectionFactory, before).subscribe();
                        }
                    });
        });
    }

    /** The transaction opened after the downstream canceled: nobody will end it, we do. */
    private static Mono<Void> abandon(TransactionSynchronizationManager synchronizationManager,
                                      ConnectionFactory connectionFactory, Object before) {
        Object bound = synchronizationManager.getResource(connectionFactory);
        if (!(bound instanceof ConnectionHolder holder) || bound == before) {
            return Mono.empty();
        }
        synchronizationManager.unbindResourceIfPossible(connectionFactory);
        Connection connection = holder.getConnection();
        log.debug("Transaction opened after cancellation: ROLLBACK and connection returned to the pool");
        return Mono.from(connection.rollbackTransaction())
                .onErrorResume(e -> {
                    log.warn("ROLLBACK of an abandoned transaction failed: {}", e.toString());
                    return Mono.empty();
                })
                .then(ConnectionFactoryUtils.releaseConnection(connection, connectionFactory))
                .onErrorResume(e -> {
                    log.warn("Connection of an abandoned transaction not returned: {}", e.toString());
                    return Mono.empty();
                });
    }
}
