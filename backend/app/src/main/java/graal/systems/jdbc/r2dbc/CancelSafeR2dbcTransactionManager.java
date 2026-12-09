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
 * Un {@link R2dbcTransactionManager} dont l'ouverture de transaction ne s'annule pas à mi-chemin
 * (2026-10-15, `fix/connexion-transaction-avortee`).
 *
 * <h2>Le défaut</h2>
 * <p>Une annulation (signal {@code cancel} de Reactor) qui arrive PENDANT {@code doBegin} — connexion
 * prise au pool, {@code BEGIN} parti, réponse pas encore reçue — laissait une connexion du pool dans
 * une transaction ouverte :</p>
 * <ol>
 *   <li>{@code R2dbcTransactionManager#doBegin} (Spring 7.0.9) ne traite que l'erreur
 *       ({@code onErrorResume} → rendre la connexion), pas l'annulation ;</li>
 *   <li>l'annulation remonte jusqu'à l'acquisition de r2dbc-pool 1.0.2, dont le
 *       {@code Operators.discardOnCancel(conn, () -> ref.release())} rend la connexion BRUTE au pool
 *       — sans passer par {@code PooledConnection#close}, donc sans le {@code ROLLBACK} que celui-ci
 *       aurait joué — même APRÈS l'avoir émise ;</li>
 *   <li>le {@code BEGIN} (souvent {@code BEGIN READ ONLY}) s'exécute quand même côté serveur.</li>
 * </ol>
 * <p>L'emprunteur suivant héritait de la transaction : {@code Skipping begin transaction because status
 * is OPEN} chez le pilote, puis « cannot execute INSERT in a read-only transaction », ou, dès qu'une
 * instruction y échouait, {@code 25P02 current transaction is aborted} sur la PREMIÈRE requête de
 * chaque demande servie par cette connexion — tant qu'une requête transactionnelle n'y jouait pas un
 * {@code ROLLBACK}. Hors transaction (auto-commit), les écritures de l'emprunteur restaient dans la
 * transaction fuyante, jamais validées.</p>
 *
 * <p>Qui annule : tout opérateur qui s'arrête au premier résultat ou à la première erreur —
 * {@code any}, {@code next}, {@code take}, {@code Mono.zip} sur une erreur, la déconnexion du client.
 * Le cas mesuré : {@code AbstractRbacService#hasAnyPermissions} ({@code flatMap(hasPermission).any(r -> r)})
 * annule les lectures de droits encore en cours ({@code @Transactional(readOnly = true)}) dès qu'un
 * droit est trouvé.</p>
 *
 * <h2>Le correctif</h2>
 * <p>L'ouverture va à son terme, détachée de l'annulation de l'aval. Si l'aval a annulé entre-temps,
 * la transaction ouverte pour rien est annulée ({@code ROLLBACK}) et sa connexion rendue PROPREMENT
 * ({@code PooledConnection#close}). Une erreur d'ouverture garde le traitement de Spring (connexion
 * rendue). Le reste — commit, rollback, annulation APRÈS l'ouverture
 * ({@code rollbackTransactionOnCancel}) — est inchangé.</p>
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
                        // Spring a déjà rendu la connexion (onErrorResume de doBegin).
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

    /** La transaction s'est ouverte après l'annulation de l'aval : personne ne la terminera, on le fait. */
    private static Mono<Void> abandon(TransactionSynchronizationManager synchronizationManager,
                                      ConnectionFactory connectionFactory, Object before) {
        Object bound = synchronizationManager.getResource(connectionFactory);
        if (!(bound instanceof ConnectionHolder holder) || bound == before) {
            return Mono.empty();
        }
        synchronizationManager.unbindResourceIfPossible(connectionFactory);
        Connection connection = holder.getConnection();
        log.debug("Transaction ouverte après annulation : ROLLBACK et connexion rendue au pool");
        return Mono.from(connection.rollbackTransaction())
                .onErrorResume(e -> {
                    log.warn("ROLLBACK d'une transaction abandonnée en échec : {}", e.toString());
                    return Mono.empty();
                })
                .then(ConnectionFactoryUtils.releaseConnection(connection, connectionFactory))
                .onErrorResume(e -> {
                    log.warn("Connexion d'une transaction abandonnée non rendue : {}", e.toString());
                    return Mono.empty();
                });
    }
}
