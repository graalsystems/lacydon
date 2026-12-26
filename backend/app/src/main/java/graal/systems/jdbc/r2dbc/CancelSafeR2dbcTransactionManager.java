package graal.systems.jdbc.r2dbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.r2dbc.spi.ConnectionFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.reactivestreams.Subscription;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.transaction.ReactiveTransaction;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Operators;
import reactor.util.context.Context;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Spring's {@link R2dbcTransactionManager}, whose opening of a transaction is never cancelled halfway
 * (2026-10-15, `fix/connexion-transaction-avortee`; second window closed on 2026-12-26).
 *
 * <h2>The defect</h2>
 * <p>A cancellation (Reactor {@code cancel} signal) that arrives WHILE a transaction opens finds nobody in charge
 * of it: the caller does not hold it yet, and Spring only handles an error. Two windows, two damages:</p>
 * <ol>
 *   <li><b>{@code BEGIN} sent, answer not received.</b> The cancellation travels up to the acquisition of r2dbc-pool
 *       1.0.2, whose {@code Operators.discardOnCancel(conn, () -> ref.release())} returns the RAW connection to the
 *       pool, without the {@code ROLLBACK} of {@code PooledConnection#close}. The next borrower inherits the
 *       transaction: "cannot execute INSERT in a read-only transaction", or {@code 25P02 current transaction is
 *       aborted} on the first statement of every request served by that connection.</li>
 *   <li><b>Answer received, transaction not handed over.</b> {@code getReactiveTransaction} ends with
 *       {@code thenReturn(status)}, and {@code MonoIgnoreThen} drops, without a word, a value that is ready once the
 *       cancellation has gone by. Nobody rolls back, nobody returns the connection: the pool counts it as taken for
 *       ever, PostgreSQL shows a session {@code idle in transaction}, and once every connection has gone that way the
 *       server answers nothing until it is restarted.</li>
 * </ol>
 *
 * <p>Who cancels: any operator that stops at the first result or the first error — {@code any}, {@code next},
 * {@code take}, {@code Mono.zip} on an error, the client disconnecting. The ordinary case is
 * {@code AbstractRbacService#hasAnyPermissions} ({@code flatMap(hasPermission).any(r -> r)}), which cancels the
 * permission reads still in progress ({@code @Transactional(readOnly = true)}) as soon as a permission is found: nearly
 * every request goes through it.</p>
 *
 * <h2>The fix</h2>
 * <p>The opening runs to completion, out of reach of the cancellation, and ONE state decides between the two outcomes:
 * the transaction is handed over to the caller, or the caller has left and it is rolled back here, by the same
 * {@link ReactiveTransactionManager#rollback} as if the caller had left a moment later. Two states, one here and one in
 * an operator ({@code Mono.create}), would leave a gap between them. The rest — commit, rollback, cancellation AFTER
 * the opening — is Spring's.</p>
 */
@Slf4j
public class CancelSafeR2dbcTransactionManager implements ReactiveTransactionManager {

    private final ReactiveTransactionManager transactions;

    public CancelSafeR2dbcTransactionManager(ConnectionFactory connectionFactory) {
        this.transactions = new R2dbcTransactionManager(connectionFactory);
    }

    @Override
    public Mono<ReactiveTransaction> getReactiveTransaction(@Nullable TransactionDefinition definition) {
        Mono<ReactiveTransaction> opening = this.transactions.getReactiveTransaction(definition);
        return new Mono<>() {
            @Override
            public void subscribe(CoreSubscriber<? super ReactiveTransaction> caller) {
                caller.onSubscribe(new Opening(opening, caller));
            }
        };
    }

    @Override
    public Mono<Void> commit(ReactiveTransaction transaction) {
        return this.transactions.commit(transaction);
    }

    @Override
    public Mono<Void> rollback(ReactiveTransaction transaction) {
        return this.transactions.rollback(transaction);
    }

    private enum State {
        /** Nothing asked yet: no connection taken. */
        WAITING,
        /** Under way, and the caller waits for it. */
        OPENING,
        /** The caller holds the transaction, or its error: it answers for the rest. */
        HANDED_OVER,
        /** The caller has left: a transaction that comes now is ours to end. */
        ABANDONED
    }

    /** One opening: what the caller sees of it (a subscription), and what Spring gives it (a subscriber). */
    @RequiredArgsConstructor
    private final class Opening implements Subscription, CoreSubscriber<ReactiveTransaction> {

        private final Mono<ReactiveTransaction> opening;
        private final CoreSubscriber<? super ReactiveTransaction> caller;
        private final AtomicReference<State> state = new AtomicReference<>(State.WAITING);

        @Override
        public Context currentContext() {
            return this.caller.currentContext();
        }

        @Override
        public void request(long n) {
            if (Operators.validate(n) && this.state.compareAndSet(State.WAITING, State.OPENING)) {
                this.opening.subscribe(this);
            }
        }

        @Override
        public void cancel() {
            // Not passed on: an opening that has begun goes to its end.
            this.state.updateAndGet(now -> now == State.HANDED_OVER ? now : State.ABANDONED);
        }

        @Override
        public void onSubscribe(Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(ReactiveTransaction opened) {
            if (this.state.compareAndSet(State.OPENING, State.HANDED_OVER)) {
                this.caller.onNext(opened);
                this.caller.onComplete();
                return;
            }
            log.debug("Transaction opened after its caller had left: rolled back, and its connection returned");
            rollback(opened).subscribe(null,
                    e -> log.warn("The rollback of a transaction whose caller had left failed: {}", e.toString()),
                    null, currentContext());
        }

        @Override
        public void onError(Throwable error) {
            // Spring has already returned the connection.
            if (this.state.compareAndSet(State.OPENING, State.HANDED_OVER)) {
                this.caller.onError(error);
            }
        }

        @Override
        public void onComplete() {
            if (this.state.compareAndSet(State.OPENING, State.HANDED_OVER)) {
                this.caller.onComplete();
            }
        }
    }
}
